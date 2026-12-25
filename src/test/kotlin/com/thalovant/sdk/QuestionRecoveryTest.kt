package com.thalovant.sdk

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One recovery window for a session and its client, and a close that ends it without leaving a connection behind. */
class QuestionRecoveryTest {
    /** Answers questions, or, once [dying], loses its link for good as a question is about to be written. */
    private class Link(private val dying: Boolean) : HiveMindRuntimeTransport {
        override var connected = false
        override val handshakeComplete get() = connected
        val questions = AtomicInteger()
        private var gone = false
        private var listener: ((ThalovantEvent) -> Unit)? = null
        override suspend fun connect(timeoutMs: Long) {
            if (gone) throw ThalovantConnectionException("The hub is away.")
            connected = true
        }
        override suspend fun disconnect() { connected = false }
        override fun addBusListener(listener: (ThalovantEvent) -> Unit): ThalovantSubscription {
            this.listener = listener
            return ThalovantSubscription { }
        }
        override suspend fun emitBus(eventType: String, data: JsonObject, context: JsonObject) {
            questions.incrementAndGet()
            if (dying) {
                gone = true
                connected = false
                throw ThalovantNotSentException("The link closed before the first byte.")
            }
            listener?.invoke(ThalovantEvent(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "ok") }, context))
        }
    }

    private fun clientOver(link: Link) = ThalovantClient(
        ThalovantIdentity.fromJson(
            """{"access_key":"k","password":"p","site_id":"s","default_master":"wss://hub.example"}""",
        ),
        transport = link, replySettleMs = 0, emptyReplyWaitMs = 0,
    )

    private fun since(began: Long) = (System.nanoTime() - began) / 1_000_000

    @Test
    fun `the client goes on with the session's recovery window`(): Unit = runBlocking {
        val first = Link(dying = false)
        val second = Link(dying = true)
        var builds = 0
        var lost = 0L
        val session = HubSession(connect = {
            builds++
            if (builds > 1 && since(lost) < 3_000) throw ThalovantConnectionException("The hub is away.")
            clientOver(if (builds == 1) first else second).also { it.connect() }
        }, warm = false)
        session.ask("first", timeoutMs = 25_000)
        first.connected = false
        lost = System.nanoTime()
        assertFailsWith<ThalovantConnectionException> { session.ask("second", timeoutMs = 25_000) }
        // The session spent 3 s or more of the 6; the client has the rest, not 6 more.
        assertTrue(since(lost) in 5_000..8_500, "took ${since(lost)} ms")
        assertEquals(1, second.questions.get())
        session.close()
    }

    @Test
    fun `a window the client spent in vain is not spent again by the session`(): Unit = runBlocking {
        val link = Link(dying = true)
        var builds = 0
        val session = HubSession(connect = {
            if (++builds > 1) throw ThalovantConnectionException("The hub is away.")
            clientOver(link).also { it.connect() }
        }, warm = false)
        assertFailsWith<ThalovantConnectionException> { session.ask("first", timeoutMs = 25_000) }
        val began = System.nanoTime()
        assertFailsWith<ThalovantConnectionException> { session.ask("second", timeoutMs = 25_000) }
        assertTrue(since(began) < 2_500, "the question after a spent window took ${since(began)} ms")
        session.close()
    }

    /** What a dial waits on while another one runs. */
    private fun dialTurn(client: ThalovantClient): Mutex =
        HiveMindWssTransport::class.java.getDeclaredField("connectMutex").apply { isAccessible = true }.get(client.transport) as Mutex

    private suspend fun noticedDown(client: ThalovantClient) {
        repeat(300) {
            if (!client.transport.connected) return
            delay(10)
        }
        error("the client never noticed the hub going away")
    }

    @Test
    fun `a dial still queued when the client closes makes no connection`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val heard = AtomicInteger()
            hub.onQuestion = { _, _ -> heard.incrementAndGet() }
            val client = hub.connectedClient()
            hub.dropAll()
            noticedDown(client)
            val turn = dialTurn(client)
            turn.lock()
            val asking = async(Dispatchers.Default) { runCatching { client.ask("hello", timeoutMs = 4_000) } }
            delay(300)
            client.close()
            turn.unlock()
            assertTrue(asking.await().isFailure)
            delay(500)
            assertFalse(client.transport.connected, "a connection was left open after close()")
            assertEquals(0, heard.get())
            client.close()
        }
    }

    @Test
    fun `a question ended by close leaves a later caller's connection up`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val client = hub.connectedClient()
            hub.goAway()
            noticedDown(client)
            val asking = async(Dispatchers.Default) { runCatching { client.ask("hello", timeoutMs = 25_000) } }
            // Past the question's first attempt, in a pause before the next one.
            delay(150)
            val turn = dialTurn(client)
            turn.lock()
            withContext(Dispatchers.IO) { hub.comeBack() }
            delay(1_000)
            client.close()
            val later = async(Dispatchers.Default) { client.connect(10_000) }
            delay(200)
            turn.unlock()
            assertTrue(asking.await().isFailure)
            later.await()
            delay(500)
            assertTrue(client.transport.connected, "the question closed a connection it had not made")
            client.close()
        }
    }
}

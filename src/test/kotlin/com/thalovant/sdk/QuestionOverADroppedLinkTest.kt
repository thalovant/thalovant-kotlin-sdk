package com.thalovant.sdk

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A question asked while the link to the hub is gone for a moment, over the
 * real WSS transport and a local hub that goes away and comes back.
 */
class QuestionOverADroppedLinkTest {
    private val heard = AtomicInteger()

    private fun answering(hub: FakeHub) {
        hub.onQuestion = { session, context ->
            heard.incrementAndGet()
            session.sendBus(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "done") }, context)
            session.sendBus(ThalovantEvents.UTTERANCE_HANDLED, context = context)
        }
    }

    private suspend fun noticedDown(client: ThalovantClient) {
        repeat(300) {
            if (!client.transport.connected) return
            delay(10)
        }
        error("the client never noticed the hub going away")
    }

    private suspend fun <T> timed(block: suspend () -> T): Pair<Result<T>, Long> {
        val began = System.nanoTime()
        val result = runCatching { block() }
        return result to (System.nanoTime() - began) / 1_000_000
    }

    @Test
    fun `a question waits for a link that comes back`(): Unit = runBlocking {
        FakeHub().use { hub ->
            answering(hub)
            val client = hub.connectedClient()
            try {
                hub.goAway()
                noticedDown(client)
                val asking = async(Dispatchers.Default) { runCatching { client.ask("turn on the lamp", timeoutMs = 25_000) } }
                delay(1500)
                withContext(Dispatchers.IO) { hub.comeBack() }
                assertEquals("done", asking.await().getOrThrow().text)
                assertEquals(1, heard.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `a question is sent when the link dies before its first byte`(): Unit = runBlocking {
        FakeHub().use { hub ->
            answering(hub)
            val client = hub.connectedClient()
            val transport = client.transport as HiveMindWssTransport
            try {
                val asking = transport.sendQueue.withLock {
                    // The question gets as far as waiting for its turn to
                    // write, then the link under it dies.
                    val started = async(Dispatchers.Default) { runCatching { client.ask("turn on the lamp", timeoutMs = 25_000) } }
                    delay(500)
                    hub.dropAll()
                    noticedDown(client)
                    started
                }
                assertEquals("done", asking.await().getOrThrow().text)
                assertEquals(1, heard.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `a question that arrived is not sent again`(): Unit = runBlocking {
        FakeHub().use { hub ->
            hub.onQuestion = { session, _ ->
                heard.incrementAndGet()
                session.socket.close(1001, "going away")
            }
            val client = hub.connectedClient()
            try {
                val (result, _) = timed { client.ask("set a timer", timeoutMs = 3_000) }
                assertTrue(result.isFailure)
                delay(500)
                assertEquals(1, heard.get())
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `a question gives up when the link stays away`(): Unit = runBlocking {
        FakeHub().use { hub ->
            answering(hub)
            val client = hub.connectedClient()
            try {
                hub.goAway()
                noticedDown(client)
                val (result, took) = timed { client.ask("turn on the lamp", timeoutMs = 25_000) }
                assertTrue(result.isFailure)
                assertTrue(took in 3_000..9_000, "gave up after $took ms, want a bounded wait of about 6 s")
                // Nothing is queued for later.
                withContext(Dispatchers.IO) { hub.comeBack() }
                delay(500)
                assertEquals(0, heard.get())
                // A whole window ran out: the next question does not wait again.
                withContext(Dispatchers.IO) { hub.goAway() }
                val (again, next) = timed { client.ask("again", timeoutMs = 25_000) }
                assertTrue(again.isFailure)
                assertTrue(next < 2_500, "the question after a spent window took $next ms")
                withContext(Dispatchers.IO) { hub.comeBack() }
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `a question to a hub never reached fails at once`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val client = ThalovantClient(hub.identity(), protocol = HubProtocol.WSS, noiseStore = HiveMindNoiseStore(hub.stateDir))
            hub.goAway()
            val (result, took) = timed { client.ask("hello", timeoutMs = 25_000) }
            assertTrue(result.isFailure)
            assertTrue(took < 2_500, "took $took ms")
            client.close()
            withContext(Dispatchers.IO) { hub.comeBack() }
        }
    }

    @Test
    fun `a question's wait ends with the caller's timeout`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val client = hub.connectedClient()
            try {
                hub.goAway()
                noticedDown(client)
                val (result, took) = timed { client.ask("hello", timeoutMs = 1_200) }
                assertTrue(result.isFailure)
                assertTrue(took < 2_500, "took $took ms")
                withContext(Dispatchers.IO) { hub.comeBack() }
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun `close ends a question's wait`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val client = hub.connectedClient()
            hub.goAway()
            noticedDown(client)
            val closer = launch(Dispatchers.Default) {
                delay(1_000)
                client.close()
            }
            val (result, took) = timed { client.ask("hello", timeoutMs = 25_000) }
            assertTrue(result.isFailure)
            assertTrue(took < 3_500, "took $took ms")
            closer.cancelAndJoin()
            withContext(Dispatchers.IO) { hub.comeBack() }
        }
    }

    @Test
    fun `a session's question waits for a link that comes back`(): Unit = runBlocking {
        FakeHub().use { hub ->
            answering(hub)
            val session = HubSession(connect = { hub.connectedClient() }, warm = false)
            try {
                assertEquals("done", session.ask("first", timeoutMs = 25_000).text)
                hub.goAway()
                delay(500)
                val asking = async(Dispatchers.Default) { runCatching { session.ask("second", timeoutMs = 25_000) } }
                delay(1500)
                withContext(Dispatchers.IO) { hub.comeBack() }
                assertEquals("done", asking.await().getOrThrow().text)
                assertEquals(2, heard.get())
            } finally {
                session.close()
            }
        }
    }
}

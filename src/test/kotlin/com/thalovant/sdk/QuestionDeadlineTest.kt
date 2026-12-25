package com.thalovant.sdk

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * One deadline and one recovery window for a question, through every layer it
 * crosses: the cases of thalovant-python-sdk's tests/test_question_deadlines.py,
 * and the redaction and port tables of its docs/question-deadlines-porting.md.
 */
class QuestionDeadlineTest {
    private val heard = AtomicInteger()
    private val links = AtomicInteger()

    private fun since(began: Long) = (System.nanoTime() - began) / 1_000_000

    private suspend fun linked(hub: FakeHub): ThalovantClient {
        hub.onQuestion = { session, context ->
            heard.incrementAndGet()
            session.sendBus(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "done") }, context)
            session.sendBus(ThalovantEvents.UTTERANCE_HANDLED, context = context)
        }
        links.incrementAndGet()
        return hub.connectedClient()
    }

    private fun line(client: ThalovantClient) = (client.transport as HiveMindWssTransport).sendQueue

    /** The link was only busy: it is the same one, it works, and the question in line never went out. */
    private suspend fun onlyTheNextOneIsSent(ask: suspend () -> ThalovantReply) {
        delay(400)
        assertEquals(0, heard.get())
        assertEquals("done", ask().text)
        assertEquals(1, heard.get())
        assertEquals(1, links.get(), "the healthy link was dropped")
    }

    @Test
    fun `a question behind another message is not written after its timeout`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val client = linked(hub)
            line(client).withLock {
                val began = System.nanoTime()
                assertFailsWith<ThalovantTimeoutException> { client.ask("too late", timeoutMs = 400) }
                assertTrue(since(began) < 1_500, "took ${since(began)} ms")
            }
            onlyTheNextOneIsSent { client.ask("two", timeoutMs = 25_000) }
            client.close()
        }
    }

    @Test
    fun `a question that times out in line does not drop the session's link`(): Unit = runBlocking {
        FakeHub().use { hub ->
            lateinit var held: ThalovantClient
            val session = HubSession(connect = { linked(hub).also { held = it } }, warm = false)
            session.connect()
            line(held).withLock {
                assertFailsWith<ThalovantTimeoutException> { session.ask("too late", timeoutMs = 400) }
            }
            onlyTheNextOneIsSent { session.ask("two", timeoutMs = 25_000) }
            session.close()
        }
    }

    @Test
    fun `a question given up while it stands in line is withdrawn`(): Unit = runBlocking {
        FakeHub().use { hub ->
            lateinit var held: ThalovantClient
            val session = HubSession(connect = { linked(hub).also { held = it } }, warm = false)
            session.connect()
            line(held).withLock {
                val asking = async(Dispatchers.Default) { session.ask("never mind", timeoutMs = 25_000) }
                delay(300)
                asking.cancelAndJoin()
            }
            onlyTheNextOneIsSent { session.ask("two", timeoutMs = 25_000) }
            session.close()
        }
    }

    @Test
    fun `a question given up before it stands in line is not written and leaves the link alone`() {
        val question = QuestionRecovery(System.nanoTime() + 20_000L * 1_000_000)
        question.leaveLine()
        assertTrue(question.heldBack)
        assertFailsWith<kotlinx.coroutines.CancellationException> { question.standInLine() }

        // The same between two attempts, once a new link is up.
        val again = QuestionRecovery(System.nanoTime() + 20_000L * 1_000_000)
        again.standInLine()
        again.stepOut()
        again.leaveLine()
        assertTrue(again.heldBack)

        // A transport of the caller's own never says it waits: the message may be out.
        val own = QuestionRecovery(System.nanoTime() + 20_000L * 1_000_000)
        own.standInLine()
        own.leaveLine()
        assertFalse(own.heldBack)

        // This SDK's own asks its place before it writes: given up in between, nothing goes out.
        val gated = QuestionRecovery(System.nanoTime() + 20_000L * 1_000_000)
        val place = gated.standInLine(gated = true)
        gated.leaveLine()
        assertTrue(gated.heldBack)
        assertFailsWith<kotlinx.coroutines.CancellationException> { place.admit() }
    }

    @Test
    fun `nothing is written after the window a session handed over`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val client = linked(hub)
            val question = QuestionRecovery(System.nanoTime() + 20_000L * 1_000_000)
            question.open()
            // The window ends while the question stands in line, long before its timeout.
            delay(QUESTION_WINDOW_MS - 400)
            line(client).withLock {
                val began = System.nanoTime()
                assertFailsWith<ThalovantConnectionException> {
                    client.askWithin("too late", 14_000, "en-us", null, null, EMPTY_JSON_OBJECT, null, null, false, question)
                }
                assertTrue(since(began) < 1_500, "took ${since(began)} ms")
            }
            assertTrue(question.heldBack)
            onlyTheNextOneIsSent { client.ask("two", timeoutMs = 25_000) }
            client.close()
        }
    }

    /** Answers every question, and closes only when [release] says so. */
    private class Slow(private val release: CompletableDeferred<Unit>? = null) : HiveMindRuntimeTransport {
        override var connected = false
        override val handshakeComplete get() = connected
        override val connectionInfo get() = ThalovantConnectionInfo(phase = if (connected) "ready" else "closed")
        val questions = AtomicInteger()
        var writing: CompletableDeferred<Unit>? = null
        private var listener: ((ThalovantEvent) -> Unit)? = null
        override suspend fun connect(timeoutMs: Long) { connected = true }
        override suspend fun disconnect() { connected = false; release?.await() }
        override fun addBusListener(listener: (ThalovantEvent) -> Unit): ThalovantSubscription {
            this.listener = listener
            return ThalovantSubscription { }
        }
        override suspend fun emitBus(eventType: String, data: JsonObject, context: JsonObject) {
            questions.incrementAndGet()
            writing?.await()
            listener?.invoke(ThalovantEvent(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "ok") }, context))
        }
    }

    private fun clientOver(link: Slow) = ThalovantClient(
        ThalovantIdentity.fromJson("""{"access_key":"k","password":"p","site_id":"s","default_master":"wss://hub.example"}"""),
        transport = link, replySettleMs = 0, emptyReplyWaitMs = 0,
    )

    @Test
    fun `a question waits for the call before it no longer than its timeout`(): Unit = runBlocking {
        val link = Slow()
        val writing = CompletableDeferred<Unit>()
        link.writing = writing
        val session = HubSession(connect = { clientOver(link).also { it.connect() } }, warm = false)
        val ahead = async(Dispatchers.Default) { session.ask("ahead", timeoutMs = 25_000) }
        while (link.questions.get() == 0) delay(10)
        val late = async(Dispatchers.Default) {
            val began = System.nanoTime()
            assertFailsWith<ThalovantTimeoutException> { session.ask("late", timeoutMs = 300) }
            since(began)
        }
        delay(1_500)
        val answered = late.isCompleted
        writing.complete(Unit)
        ahead.await()
        assertTrue(answered, "took ${late.await()} ms")
        assertEquals(1, link.questions.get())
        session.close()
    }

    @Test
    fun `the first dial ends with the question's timeout`(): Unit = runBlocking {
        val session = HubSession(connect = { delay(4_000); throw ThalovantConnectionException("The hub is away.") }, warm = false)
        val began = System.nanoTime()
        assertFailsWith<ThalovantTimeoutException> { session.ask("hello", timeoutMs = 400) }
        assertTrue(since(began) < 2_000, "took ${since(began)} ms")
        session.close()
    }

    @Test
    fun `a dead link that is slow to close is not the question's time`(): Unit = runBlocking {
        val release = CompletableDeferred<Unit>()
        val dead = Slow(release)
        val second = Slow()
        var builds = 0
        val session = HubSession(connect = { clientOver(if (++builds == 1) dead else second).also { it.connect() } }, warm = false)
        assertEquals("ok", session.ask("one", timeoutMs = 25_000).text)
        dead.connected = false
        val asking = async(Dispatchers.Default) {
            val began = System.nanoTime()
            assertFailsWith<ThalovantException> { session.ask("two", timeoutMs = 500) }
            since(began)
        }
        delay(2_000)
        val answered = asking.isCompleted
        release.complete(Unit)
        assertTrue(answered, "took ${asking.await()} ms")
        assertEquals("ok", session.ask("three", timeoutMs = 25_000).text)
        assertEquals(listOf(1, 1, 2), listOf(dead.questions.get(), second.questions.get(), builds))
        session.close()
    }

    @Test
    fun `an older wait does not take back newer proof`(): Unit = runBlocking {
        val proof = LinkProof()
        proof.cameUp()
        delay(2)
        val older = QuestionWait(System.nanoTime() + 30_000L * 1_000_000)
        delay(2)
        proof.cameUp()
        proof.spent(older)
        assertTrue(proof.holds, "the link that came back was put in doubt")
        delay(2)
        proof.spent(QuestionWait(System.nanoTime() + 30_000L * 1_000_000))
        assertFalse(proof.holds)
    }
}

/** The redaction and port tables of thalovant-python-sdk's docs/question-deadlines-porting.md. */
class PortingTablesTest {
    @Test
    fun `redaction is the same as Python's`() {
        val cases = listOf(
            "\u0000https://user:pw@host" to "\u0000https://host",
            "\u0000\u000Chttps:user:pw@host" to "\u0000\u000Chttps:host",
            "\u0000//user:pw@host/x" to "\u0000//host/x",
            "ht\ttps://user:pw@\nhost/a" to "ht\ttps://\nhost/a",
            "ht\ttps:/user:p\nw@\r\nhost/a\nb" to "ht\ttps:/\r\nhost/a\nb",
            "https://\tuser:pw@host" to "https://\thost",
            "HTTPS://user:pw@Host/x?#" to "HTTPS://Host/x?#",
            "https:user:pw@host" to "https:host",
            "ws:/user:pw@host" to "ws:/host",
            "https:///user:pw@host" to "https:///host",
            "https:\\\\user:pw@host/a@b" to "https:\\\\host/a@b",
            "https://user:pw@[::1/hive" to "https://[::1/hive",
            "mqtts://user:pw@host:8883/a@b" to "mqtts://host:8883/a@b",
            "mqtt:\\\\user:pw@host" to "mqtt:\\\\host",
            "mqtt:/alice@example.com" to "mqtt:/alice@example.com",
            "mqtt:///topic@name" to "mqtt:///topic@name",
            "mqtt:alice@example.com" to "mqtt:alice@example.com",
            "https://host/a@b" to "https://host/a@b",
            "\u00A0https:user:pw@host" to "\u00A0https:host",
        )
        for ((given, expected) in cases) {
            assertEquals(expected, redactEndpointCredentials(given), given)
            // The strings inside a hub or client map go through the same function.
            val map = buildJsonObject { put("spec", buildJsonObject { put("note", given) }) }
            val shown = result(map, "wss://host.example").asJson()
            for (name in listOf("hub", "client")) {
                assertEquals(expected, shown[name]!!.jsonObject["spec"]!!.jsonObject.optionalContent("note"), "$name: $given")
            }
        }
    }

    private fun JsonObject.optionalContent(name: String) = (get(name) as kotlinx.serialization.json.JsonPrimitive).content

    private fun result(map: JsonObject, endpoint: String) =
        BootstrapIdentityResult(withPort("{}"), map, map, SelectedHubEndpoint(HubProtocol.WSS, endpoint))

    @Test
    fun `printing a create result shows no URL userinfo`() {
        val made = result(buildJsonObject { put("url", "https:/zoe:LEAK@host.example") }, "wss://zoe:LEAK@host.example/x")
        for (shown in listOf(made.toString(), made.endpoint.toString(), made.asJson().toString())) {
            assertFalse("LEAK" in shown || "zoe" in shown, shown)
        }
        assertTrue("wss://host.example/x" in made.endpoint.toString())
    }

    private fun withPort(fields: String) = ThalovantIdentity(JsonObject(
        ThalovantJson.parseToJsonElement(fields).jsonObject +
            ThalovantJson.parseToJsonElement("""{"access_key":"k","password":"p","site_id":"s","default_master":"wss://hub.example"}""").jsonObject,
    ))

    @Test
    fun `a blank port hides no other`() {
        val cases = listOf(
            """{"defaultPort":"","port":5681}""" to 5681,
            """{"default_port":"","defaultPort":5681}""" to 5681,
            """{"defaultPort":null,"port":5681}""" to 5681,
            """{"defaultPort":"  ","port":5681}""" to 5681,
            """{"defaultPort":"  "}""" to 5679,
            """{"hub_http_port":5682,"port":"5681"}""" to 5681,
            """{"defaultPort":0,"port":5681}""" to 5679,
            """{"port":5681.0}""" to 5681,
        )
        for ((fields, expected) in cases) assertEquals(expected, withPort(fields).defaultPort, fields)
        for (fields in listOf("""{"defaultPort":"nope","port":5681}""", """{"port":{}}""")) {
            assertFailsWith<ThalovantIdentityException>(fields) { withPort(fields) }
        }
    }
}

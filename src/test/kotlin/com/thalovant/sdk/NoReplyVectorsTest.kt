package com.thalovant.sdk

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A hub that answers each send with [events], then says nothing more. */
private class ScriptedHub : HiveMindRuntimeTransport {
    @Volatile override var connected = false
    override val handshakeComplete get() = connected
    @Volatile var disconnects = 0
    private val bus = CopyOnWriteArrayList<(ThalovantEvent) -> Unit>()
    private val frames = CopyOnWriteArrayList<(JsonObject) -> Unit>()
    @Volatile var events: List<Pair<String, JsonObject>> = emptyList()
    /** What the hub says the conversation now is, added to each bus event's session. */
    @Volatile var session: JsonObject = EMPTY_JSON_OBJECT
    /** The context of every utterance the client sent. */
    val sent = CopyOnWriteArrayList<JsonObject>()

    override suspend fun connect(timeoutMs: Long) { connected = true }
    override suspend fun disconnect() { disconnects++; connected = false }
    override fun addBusListener(listener: (ThalovantEvent) -> Unit): ThalovantSubscription {
        bus.add(listener); return ThalovantSubscription { bus.remove(listener) }
    }
    override fun addHiveMessageListener(listener: (JsonObject) -> Unit): ThalovantSubscription {
        frames.add(listener); return ThalovantSubscription { frames.remove(listener) }
    }
    override suspend fun emitBus(eventType: String, data: JsonObject, context: JsonObject) {
        sent.add(context)
        val answered = JsonObject(context + ("session" to JsonObject(context["session"]!!.jsonObject + session)))
        for ((type, payload) in events) bus.forEach { it(ThalovantEvent(type, payload, answered)) }
    }
    override suspend fun sendHiveFrame(message: JsonObject) {
        val id = message["metadata"]!!.jsonObject["query_id"]!!.jsonPrimitive.content
        for ((type, payload) in events) {
            val inner = hiveMessage("bus", buildJsonObject {
                put("type", type); put("data", payload); put("context", EMPTY_JSON_OBJECT)
            })
            val frame = hiveMessage("query", inner, buildJsonObject { put("query_id", id) })
            frames.forEach { it(frame) }
        }
    }
}

/**
 * How an ask ends when nothing is said, against the shared vectors.
 *
 * `no-reply-vectors.json` is the Python reference's, vendored unchanged:
 * handled with nothing said is [ThalovantNoReplyException], and a hub that
 * never said it finished is a plain [ThalovantTimeoutException].
 */
class NoReplyVectorsTest {

    private fun vectors(name: String): JsonObject =
        ThalovantJson.parseToJsonElement(
            javaClass.getResourceAsStream("/thalovant/$name")!!.bufferedReader().use { it.readText() },
        ).jsonObject

    private fun client(hub: ScriptedHub) = ThalovantClient(ThalovantIdentity(ThalovantJson.parseToJsonElement(
        """{"access_key":"access","password":"password","crypto_key":"0123456789abcdef","site_id":"site","default_master":"wss://hub.example"}""",
    ).jsonObject), transport = hub)

    private fun event(type: String, utterance: String? = null): Pair<String, JsonObject> =
        type to buildJsonObject { utterance?.let { put("utterance", it) } }

    private suspend fun ThalovantClient.run(query: Boolean, timeoutMs: Long = SILENT_MS): ThalovantReply =
        if (query) query("stop", timeoutMs = timeoutMs, queryId = "fixture") else ask("stop", timeoutMs = timeoutMs)

    @Test
    fun `an ask ends the way its vector names`() = runBlocking {
        val cases = vectors("no-reply-vectors.json")["cases"]!!.jsonArray.map { it.jsonObject }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val name = case["name"]!!.jsonPrimitive.content
            val query = when (val transport = case["transport"]!!.jsonPrimitive.content) {
                "bus" -> false
                "query" -> true
                else -> fail("$name: unknown transport $transport")
            }
            val hub = ScriptedHub()
            hub.events = case["events"]!!.jsonArray.map { it.jsonObject }
                .map { it["type"]!!.jsonPrimitive.content to it["data"]!!.jsonObject }
            val sdk = client(hub)
            val expect = case["expect"]!!.jsonObject
            val kind = expect["kind"]!!.jsonPrimitive.content
            // Only a hub that stays silent is meant to run the deadline out; a
            // busy machine must not do it to the cases the hub answers.
            val deadline = if (kind == "timeout") SILENT_MS else ANSWERED_MS
            when (kind) {
                "reply" -> assertEquals(expect["text"]!!.jsonPrimitive.content, sdk.run(query, deadline).text, name)
                "no_reply" -> {
                    val error: ThalovantException = assertFailsWith<ThalovantNoReplyException>(name) { sdk.run(query, deadline) }
                    // Code that asked "did this time out?" before still matches.
                    assertIs<ThalovantTimeoutException>(error, name)
                    assertIs<ThalovantTimeout>(error, name)
                }
                "timeout" -> {
                    val error = assertFailsWith<ThalovantException>(name) { sdk.run(query, deadline) }
                    assertEquals(ThalovantTimeoutException::class, error::class, "$name: the hub never answered")
                }
                "unanswered" -> {
                    assertFailsWith<ThalovantUnansweredException>(name) { sdk.run(query, deadline) }
                }
                else -> fail("$name: unknown kind $kind")
            }
        }
    }

    @Test
    fun `a deadline after frames that do not end the turn is a plain timeout`() = runBlocking {
        for (query in listOf(false, true)) {
            for (events in listOf(
                listOf(event("speak", "   ")),
                listOf(event(ThalovantEvents.AUDIO_QUEUE)),
            )) {
                val hub = ScriptedHub()
                hub.events = events
                val error = assertFailsWith<ThalovantException> { client(hub).run(query) }
                assertEquals(ThalovantTimeoutException::class, error::class, "query=$query $events")
                // The words must not claim the hub finished.
                val message = error.message.orEmpty()
                assertTrue("did not" in message, message)
                assertFalse("without a speak reply" in message, message)
            }
        }
    }

    @Test
    fun `a failure then the end of the turn is the failure`() = runBlocking {
        val denied = ScriptedHub()
        denied.events = listOf(event(ThalovantEvents.POLICY_DENIED), event(ThalovantEvents.UTTERANCE_HANDLED))
        assertFailsWith<ThalovantPolicyDeniedException> { client(denied).run(query = false, ANSWERED_MS) }

        val unmatched = ScriptedHub()
        unmatched.events = listOf(event(ThalovantEvents.INTENT_UNMATCHED, "blorp"), event("hive.query.complete"))
        val error = assertFailsWith<ThalovantRuntimeException> { client(unmatched).run(query = true, ANSWERED_MS) }
        assertEquals("Hub reported ${ThalovantEvents.INTENT_UNMATCHED}.", error.message)
    }

    @Test
    fun `a hub session keeps its link on no reply and drops it on a timeout`() = runBlocking {
        val hub = ScriptedHub()
        var builds = 0
        val session = HubSession(connect = { builds++; client(hub).also { it.connect() } }, warm = false)
        try {
            hub.events = listOf(event(ThalovantEvents.UTTERANCE_HANDLED))
            assertFailsWith<ThalovantNoReplyException> { session.ask("stop", timeoutMs = ANSWERED_MS) }
            assertTrue(session.held)
            assertTrue(session.connected.value)
            assertEquals(0, hub.disconnects)

            hub.events = listOf(event("speak", "hello"), event(ThalovantEvents.UTTERANCE_HANDLED))
            assertEquals("hello", session.ask("hi", timeoutMs = ANSWERED_MS).text)
            assertEquals(1, builds)

            hub.events = emptyList()
            val error = assertFailsWith<ThalovantTimeoutException> { session.ask("hi", timeoutMs = SILENT_MS) }
            assertEquals(ThalovantTimeoutException::class, error::class)
            assertFalse(session.held)
            // The question's time is over, so the link is closed beside it.
            kotlinx.coroutines.withTimeoutOrNull(5_000) { while (hub.disconnects == 0) kotlinx.coroutines.delay(5) }
            assertEquals(1, hub.disconnects)
        } finally {
            session.close()
        }
    }

    @Test
    fun `a silent turn's conversation state travels with the next ask`() = runBlocking {
        // The session keeps the link on no reply, so what the handled turn said
        // the conversation is has to be on file before the exception is thrown.
        val hub = ScriptedHub()
        val session = HubSession(connect = { client(hub).also { it.connect() } }, warm = false)
        val handlers = ThalovantJson.parseToJsonElement("""[{"skill_id":"timer"}]""")
        suspend fun silentTurn() {
            assertFailsWith<ThalovantNoReplyException> {
                session.ask("stop", timeoutMs = ANSWERED_MS, sessionId = "kitchen")
            }
        }
        fun lastSent() = hub.sent.last()["session"]!!.jsonObject["converse_handlers"]
        try {
            hub.events = listOf(event(ThalovantEvents.UTTERANCE_HANDLED))
            hub.session = buildJsonObject { put("converse_handlers", handlers) }
            silentTurn()
            assertNull(lastSent())

            // The next turn carries it, and this one ends with nothing active.
            hub.session = buildJsonObject { put("converse_handlers", JsonArray(emptyList())) }
            silentTurn()
            assertEquals(handlers, lastSent())

            // Cleared is state too: the old handlers must not come back.
            hub.session = EMPTY_JSON_OBJECT
            silentTurn()
            assertNull(lastSent())
        } finally {
            session.close()
        }
    }

    private companion object {
        const val SILENT_MS = 500L
        const val ANSWERED_MS = 5_000L
    }
}

package com.thalovant.sdk

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A kept hub session id: the name a hub files a connection under, so what it
 * says later still arrives after a reconnect. The cases of
 * thalovant-python-sdk's tests/test_hub_session_id.py.
 */
class HubSessionIdTest {
    private val name = "kitchen-speaker-0123456789abcdef"

    private fun client(hub: FakeHub, id: String? = name): ThalovantClient {
        hub.onQuestion = { session, context ->
            session.sendBus(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "done") }, context)
            session.sendBus(ThalovantEvents.UTTERANCE_HANDLED, context = context)
        }
        val store = HiveMindNoiseStore(hub.stateDir)
        return if (id == null) ThalovantClient(hub.identity(), replySettleMs = 10, noiseStore = store)
        else ThalovantClient(hub.identity(), replySettleMs = 10, noiseStore = store, userAgent = "kitchen-speaker", hubSessionId = id)
    }

    /** What the newest connection called itself in its HELLO. */
    private fun declared(hub: FakeHub): String {
        val frame = hub.sessions.last().received.poll(5, TimeUnit.SECONDS)!!
        assertEquals("hello", frame["msg_type"]!!.jsonPrimitive.content)
        return id(frame["payload"]!!.jsonObject)
    }

    private fun id(holder: JsonObject) = holder["session"]!!.jsonObject["session_id"]!!.jsonPrimitive.content

    @Test
    fun `each connection has a new session id unless one is given`() = runBlocking {
        FakeHub().use { hub ->
            val client = client(hub, id = null)
            client.connect(10_000)
            val first = declared(hub)
            client.close()
            client.connect(10_000)
            assertNotEquals(first, declared(hub))
            client.close()
        }
    }

    @Test
    fun `the given session id is every connection's name`() = runBlocking {
        FakeHub().use { hub ->
            val client = client(hub)
            client.connect(10_000)
            assertEquals(name, declared(hub))
            client.close()
            client.connect(10_000)
            assertEquals(name, declared(hub))
            client.close()

            val rebuilt = client(hub)
            rebuilt.connect(10_000)
            assertEquals(name, declared(hub))
            rebuilt.close()
        }
    }

    @Test
    fun `a hub session that rebuilds its client keeps the name`() = runBlocking {
        FakeHub().use { hub ->
            lateinit var held: ThalovantClient
            val session = HubSession(connect = { client(hub).also { held = it; it.connect(10_000) } }, warm = false)
            session.emit("thalovant.test")
            assertEquals(name, declared(hub))
            held.close()
            session.emit("thalovant.test")
            assertEquals(2, hub.attempts.get())
            assertEquals(name, declared(hub))
            session.close()
        }
    }

    @Test
    fun `a message that names no session belongs to the kept one`() = runBlocking {
        FakeHub().use { hub ->
            val client = client(hub)
            client.connect(10_000)
            val session = hub.sessions.last()
            suspend fun sent(type: String, send: suspend () -> Unit): String {
                send()
                return id(session.awaitBus(type)!!["context"]!!.jsonObject)
            }
            assertEquals(name, sent("thalovant.test") { client.emit("thalovant.test") })
            val own = buildJsonObject { put("session", buildJsonObject { put("session_id", "own") }) }
            assertEquals("own", sent("thalovant.test") { client.emit("thalovant.test", context = own) })
            val question = ThalovantEvents.RECOGNIZER_LOOP_UTTERANCE
            assertEquals(name, sent(question) { client.sendUtterance("hello") })
            assertEquals(name, sent(question) { client.ask("hello", timeoutMs = 10_000) })
            assertEquals("own", sent(question) { client.ask("hello", timeoutMs = 10_000, sessionId = "own") })
            client.close()
        }
    }

    @Test
    fun `what the hub says after a reconnect arrives`() = runBlocking {
        FakeHub().use { hub ->
            val client = client(hub)
            val heard = java.util.concurrent.LinkedBlockingQueue<String>()
            val listening = client.on(ThalovantEvents.SPEAK) { heard.add(it.text) }
            client.ask("remind me", timeoutMs = 10_000)
            assertEquals("done", heard.poll(5, TimeUnit.SECONDS))
            assertEquals(name, declared(hub))
            hub.dropAll()
            while (client.transport.connected) kotlinx.coroutines.delay(10)
            client.connect(10_000)
            // The hub looks its peer up by this name.
            assertEquals(name, declared(hub))
            hub.sessions.last().sendBus(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "time is up") })
            assertEquals("time is up", heard.poll(5, TimeUnit.SECONDS))
            listening.close()
            client.close()
        }
    }

    @Test
    fun `a name a hub could not use is refused`() {
        FakeHub().use { hub ->
            for (bad in listOf("", "default", "a::b", "has space", "x".repeat(129), "caf\u00e9", "a\n")) {
                assertFailsWith<IllegalArgumentException>(bad) { client(hub, bad) }
            }
            assertEquals("x".repeat(128), HiveMindWssTransport(hub.identity(), hubSessionId = "x".repeat(128)).hubSessionId)
            assertEquals(null, HiveMindWssTransport(hub.identity(), "kitchen-speaker").hubSessionId)
        }
    }
}

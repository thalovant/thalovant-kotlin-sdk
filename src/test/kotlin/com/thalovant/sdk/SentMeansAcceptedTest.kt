package com.thalovant.sdk

import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A send that returns means the hub holds the session.
 *
 * After an XX handshake the hub answers this client's key with silence or with
 * a close, and the close can come after the client has written. The fake hub
 * therefore reads the client's HELLO and its event before it refuses, or waits
 * 200 ms: a close that wins that race makes the write fail, and a test then
 * passes for the wrong reason.
 */
class SentMeansAcceptedTest {

    private val received = ThalovantEvent("thalovant.test.asked", EMPTY_JSON_OBJECT, buildJsonObject { put("source", "hub") })

    /** Every public call that returns once a frame is written. */
    private val sends: Map<String, suspend (ThalovantClient) -> Unit> = mapOf(
        "emit" to { it.emit("thalovant.test") },
        "sendUtterance" to { it.sendUtterance("turn on the lamp") },
        "reply" to { it.reply(received, "thalovant.test.answer") },
        "sendAction" to { it.sendAction("launch") },
        "sendCode" to { it.sendCode("001-09") },
        "propagate" to { it.propagate("thalovant.test") },
        "escalate" to { it.escalate("thalovant.test") },
        "broadcast" to { it.broadcast("thalovant.test") },
        "conversation.emit" to { it.conversation("stable").emit("thalovant.test") },
        "conversation.sendUtterance" to { it.conversation("stable").sendUtterance("turn on the lamp") },
        "conversation.sendAction" to { it.conversation("stable").sendAction("launch") },
        "conversation.sendCode" to { it.conversation("stable").sendCode("001-09") },
        "transport.emitBus" to { it.transport.emitBus("thalovant.test", EMPTY_JSON_OBJECT, EMPTY_JSON_OBJECT) },
        "transport.sendHiveFrame" to { it.transport.sendHiveFrame(hiveMessage("propagate", EMPTY_JSON_OBJECT)) },
    )

    /** Every send against a close with no status, and one of them against 1008. */
    private fun refusedSends(): List<Triple<Int, String, suspend (ThalovantClient) -> Unit>> =
        sends.map { (name, send) -> Triple(1005, name, send) } + Triple(1008, "emit", sends.getValue("emit"))

    /** A client whose `connect` does not wait for the hub's verdict: the window set to [windowMs]. */
    private fun eager(hub: FakeHub, windowMs: Long = 0): ThalovantClient = ThalovantClient(
        hub.identity(), transport = HiveMindWssTransport(hub.identity(), DEFAULT_USER_AGENT, null, HiveMindNoiseStore(hub.stateDir), windowMs),
        replySettleMs = 10,
    )

    private suspend fun until(what: String, condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(2)
        what
    }

    /**
     * A client that had a link, lost it, and is dialling again: returns once
     * the new handshake is over and the hub has yet to say what it thinks.
     */
    private suspend fun CoroutineScope.redialling(hub: FakeHub, client: ThalovantClient): Deferred<Result<Unit>> {
        hub.offerKk = false
        client.connect(10_000)
        hub.dropAll()
        until("the drop is noticed") { !client.transport.connected }
        hub.refuseNext.set(1)
        val dialling = async(Dispatchers.Default) { runCatching { client.connect(10_000) } }
        until("the second handshake ends") { client.transport.connected && client.transport.handshakeComplete }
        return dialling
    }

    /** The session the hub opens after the first [known]: it does so only once it has read the client's last message. */
    private suspend fun newSession(hub: FakeHub, known: Int = 0): FakeHub.Session {
        until("the hub has the session") { hub.sessions.size > known }
        return hub.sessions.last()
    }

    @Test
    fun `an emit on a link the hub refuses fails with the refusal`() {
        for (code in listOf(1000, 1005, 1008)) {
            FakeHub().use { hub ->
                hub.refuseNext.set(1)
                hub.refusalCode = code
                hub.refusalDelayMs = 200
                val client = ThalovantClient(hub.identity(), protocol = HubProtocol.WSS, noiseStore = HiveMindNoiseStore(hub.stateDir))
                runBlocking {
                    try {
                        val outcome = runCatching { client.emit("thalovant.test") }
                        assertIs<ThalovantClientKeyRejectedException>(outcome.exceptionOrNull(), "close $code: $outcome")
                        assertEquals(1, hub.attempts.get(), "a refusal is not dialled again")
                    } finally {
                        client.close()
                    }
                }
            }
        }
    }

    @Test
    fun `no send is reported as sent on a link another call is still dialling`() {
        val wrong = mutableListOf<String>()
        for ((code, name, send) in refusedSends()) {
            FakeHub().use { hub ->
                hub.refusalCode = code
                hub.refusalReads = 2 // the HELLO and this send's own frame
                val client = ThalovantClient(hub.identity(), protocol = HubProtocol.WSS, noiseStore = HiveMindNoiseStore(hub.stateDir))
                runBlocking {
                    try {
                        val dialling = redialling(hub, client)
                        val outcome = runCatching { withTimeout(5_000) { send(client) } }
                        if (outcome.exceptionOrNull() !is ThalovantClientKeyRejectedException) wrong += "$name, close $code: $outcome"
                        dialling.await()
                        assertEquals(2, hub.refusedFrames.size, "$name wrote its frame once")
                    } finally {
                        client.close()
                    }
                }
            }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `no send is reported as sent when connect was told not to wait`() {
        val wrong = mutableListOf<String>()
        for ((code, name, send) in refusedSends()) {
            FakeHub().use { hub ->
                hub.refuseNext.set(1)
                hub.refusalCode = code
                hub.refusalReads = 2
                val client = eager(hub)
                runBlocking {
                    try {
                        client.connect()
                        val outcome = runCatching { withTimeout(5_000) { send(client) } }
                        if (outcome.exceptionOrNull() !is ThalovantClientKeyRejectedException) wrong += "$name, close $code: $outcome"
                    } finally {
                        client.close()
                    }
                }
            }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `a session's emit and reply fail with the refusal too`() {
        FakeHub().use { hub ->
            hub.offerKk = false // the second link would be KK, and accepted
            hub.refusalReads = 2
            runBlocking {
                for (send in listOf<suspend (HubSession) -> Unit>({ it.emit("thalovant.test") }, { it.reply(received, "thalovant.test.answer") })) {
                    hub.refuseNext.set(1)
                    val session = HubSession(connect = { eager(hub).also { it.connect() } }, warm = false)
                    try {
                        assertFailsWith<ThalovantClientKeyRejectedException> { withTimeout(5_000) { send(session) } }
                    } finally {
                        session.close()
                    }
                }
            }
        }
    }

    @Test
    fun `a question on a link the hub refuses is refused at once and sent once`() {
        FakeHub().use { hub ->
            hub.refusalReads = 2
            val client = ThalovantClient(hub.identity(), protocol = HubProtocol.WSS, noiseStore = HiveMindNoiseStore(hub.stateDir))
            runBlocking {
                try {
                    val dialling = redialling(hub, client)
                    val elapsed = measureTimeMillis {
                        assertFailsWith<ThalovantClientKeyRejectedException> { client.ask("turn on the lamp", timeoutMs = 8_000) }
                    }
                    assertTrue(elapsed < 3_000, "the refusal ends the question, not its deadline: $elapsed ms")
                    dialling.await()
                    assertEquals(2, hub.refusedFrames.size)
                    assertEquals(2, hub.attempts.get(), "a refused question is not tried on another link")
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `connect and the health checks wait for the verdict on a link another call is dialling`() {
        val checks: Map<String, suspend (ThalovantClient) -> Throwable?> = mapOf(
            "connect" to { runCatching { it.connect() }.exceptionOrNull() },
            "connectWithInfo" to { runCatching { it.connectWithInfo() }.exceptionOrNull() },
            "healthcheck" to { runCatching { it.healthcheck() }.exceptionOrNull() },
        )
        for ((name, check) in checks) FakeHub().use { hub ->
            hub.refusalDelayMs = 200
            val client = ThalovantClient(hub.identity(), protocol = HubProtocol.WSS, noiseStore = HiveMindNoiseStore(hub.stateDir))
            runBlocking {
                try {
                    val dialling = redialling(hub, client)
                    hub.refuseNext.set(5)
                    assertIs<ThalovantClientKeyRejectedException>(check(client), name)
                    dialling.await()
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `the health checks report the refusal when connect was told not to wait`() {
        for (code in listOf(1005, 1008)) FakeHub().use { hub ->
            hub.offerKk = false // the second link would be KK, and accepted
            hub.refuseNext.set(2)
            hub.refusalCode = code
            hub.refusalDelayMs = 200
            runBlocking {
                val client = eager(hub)
                try {
                    assertFailsWith<ThalovantClientKeyRejectedException> { client.healthcheck() }
                } finally {
                    client.close()
                }
                val other = eager(hub)
                try {
                    val report = other.doctor()
                    assertFalse(report.ok)
                    val connect = report.checks.single { it.name == "connect" }
                    assertFalse(connect.ok)
                    assertTrue("re-pair, or share the key folder" in connect.detail, connect.detail)
                } finally {
                    other.close()
                }
            }
        }
    }

    @Test
    fun `a link the hub keeps passes the health checks unchanged`() {
        FakeHub().use { hub ->
            runBlocking {
                val client = eager(hub)
                try {
                    assertTrue(client.healthcheck().ok)
                    assertEquals("Authenticated WSS transport state.", client.doctor().checks.single { it.name == "connect" }.detail)
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a close with no status during the handshake is a refusal`() {
        FakeHub().use { hub ->
            hub.refusalCode = 1005
            hub.refuseAccessKey = true
            runBlocking { assertFailsWith<ThalovantIdentityException> { hub.connectedClient() } }
        }
    }

    @Test
    fun `a close with no status after a KK first message is followed by XX`() {
        FakeHub().use { hub ->
            runBlocking {
                hub.connectedClient().close()
                hub.refusalCode = 1005
                hub.serverKey = Noise.randomKey()
                assertFailsWith<ThalovantHubIdentityChangedException> { hub.connectedClient() }
                assertEquals(listOf("KKpsk0", "XXpsk2"), hub.patternsChosen.takeLast(2))
            }
        }
    }

    @Test
    fun `a drop inside the window is a lost connection, not a refusal`() {
        FakeHub().use { hub ->
            hub.refuseNext.set(1)
            hub.refusalCode = 1011
            hub.refusalReads = 2
            runBlocking {
                val client = eager(hub)
                try {
                    client.connect()
                    val failure = assertFailsWith<ThalovantConnectionException> { client.emit("thalovant.test") }
                    assertFalse(failure is ThalovantNotSentException, "the frame was written; nothing may send it again")
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `the first send on a silent XX link returns after the window, and the hub has it`() {
        FakeHub().use { hub ->
            runBlocking {
                val client = eager(hub)
                try {
                    client.connect()
                    val first = measureTimeMillis { client.emit("thalovant.test.first") }
                    val second = measureTimeMillis { client.emit("thalovant.test.second") }
                    assertTrue(first in 400..3_000, "the first send took $first ms")
                    assertTrue(second < 300, "the second send took $second ms")
                    assertNotNull(hub.sessions.single().awaitBus("thalovant.test.first"))
                    assertNotNull(hub.sessions.single().awaitBus("thalovant.test.second"))
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a paired link and a link the hub has spoken on do not wait`() {
        FakeHub().use { hub ->
            runBlocking {
                hub.connectedClient().close() // pins both ways: the next one is KK
                val paired = eager(hub)
                try {
                    paired.connect()
                    assertEquals("KKpsk0", hub.patternsChosen.last())
                    assertTrue(measureTimeMillis { paired.emit("thalovant.test") } < 300)
                } finally {
                    paired.close()
                }
                hub.offerKk = false
                val spoken = eager(hub)
                try {
                    val heard = kotlinx.coroutines.CompletableDeferred<Unit>()
                    spoken.on("hub.ready") { heard.complete(Unit) }
                    val known = hub.sessions.size
                    spoken.connect()
                    newSession(hub, known).sendBus("hub.ready")
                    withTimeout(5_000) { heard.await() }
                    assertTrue(measureTimeMillis { spoken.emit("thalovant.test") } < 300)
                } finally {
                    spoken.close()
                }
            }
        }
    }

    @Test
    fun `closing the client during the wait ends it quietly`() {
        FakeHub().use { hub ->
            runBlocking {
                val client = eager(hub)
                client.connect()
                val sending = async(Dispatchers.Default) { runCatching { client.emit("thalovant.test") } }
                assertNotNull(newSession(hub).awaitBus("thalovant.test"))
                val elapsed = measureTimeMillis {
                    client.close()
                    assertNull(withTimeout(5_000) { sending.await() }.exceptionOrNull())
                }
                assertTrue(elapsed < 400, "close() did not wake the send: $elapsed ms")
            }
        }
    }

    @Test
    fun `a session dropping its client is not the caller closing it`() {
        FakeHub().use { hub ->
            runBlocking {
                val session = HubSession(connect = { eager(hub).also { it.connect() } }, warm = false)
                try {
                    session.connect()
                    val sending = async(Dispatchers.Default) { runCatching { session.reply(received, "thalovant.test.answer") } }
                    assertNotNull(newSession(hub).awaitBus("thalovant.test.answer"))
                    // A question that times out makes the session drop its link.
                    launch(Dispatchers.Default) { runCatching { session.ask("hello", timeoutMs = 50) } }
                    assertIs<ThalovantConnectionException>(withTimeout(5_000) { sending.await() }.exceptionOrNull())
                } finally {
                    session.close()
                }
            }
        }
    }

    @Test
    fun `a program that holds its thread past the window still gets the refusal`() {
        FakeHub().use { hub ->
            hub.refuseNext.set(1)
            hub.refusalReads = 2
            hub.refusalDelayMs = 100
            // One thread for the send and for the work that blocks it.
            runBlocking {
                val client = eager(hub)
                try {
                    client.connect()
                    val sending = async { runCatching { client.emit("thalovant.test") } }
                    launch {
                        until("the hub has the frame") { hub.refusedFrames.size == 2 }
                        Thread.sleep(1_200)
                    }
                    assertIs<ThalovantClientKeyRejectedException>(sending.await().exceptionOrNull())
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a connect whose thread is held past the window still gets the refusal`() {
        FakeHub().use { hub ->
            hub.refuseNext.set(1)
            hub.refusalDelayMs = 100
            runBlocking {
                val client = ThalovantClient(hub.identity(), protocol = HubProtocol.WSS, noiseStore = HiveMindNoiseStore(hub.stateDir))
                try {
                    val connecting = async { runCatching { client.connect(10_000) } }
                    launch {
                        until("the hub has the HELLO") { hub.refusedFrames.isNotEmpty() }
                        Thread.sleep(1_200)
                    }
                    assertIs<ThalovantClientKeyRejectedException>(connecting.await().exceptionOrNull())
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a refusal read before the caller closes is still raised`() {
        FakeHub().use { hub ->
            hub.refuseNext.set(1)
            hub.refusalReads = 2
            runBlocking {
                val client = eager(hub)
                client.connect()
                val sending = async { runCatching { client.emit("thalovant.test") } }
                launch {
                    until("the hub has the frame") { hub.refusedFrames.size == 2 }
                    // The send's thread is held here: the hub's close is read
                    // and the client closed before the send can look.
                    val ended = (client.transport as HiveMindWssTransport).linkEnded()
                    while (!ended.isCompleted) Thread.sleep(5)
                    client.transport.disconnect()
                    client.close()
                }
                assertIs<ThalovantClientKeyRejectedException>(sending.await().exceptionOrNull())
            }
        }
    }

    @Test
    fun `each send gets the verdict of the link it was written on`() {
        FakeHub().use { hub ->
            hub.offerKk = false
            hub.refuseNext.set(1)
            hub.refusalReads = 2
            runBlocking {
                val client = eager(hub)
                try {
                    client.connect()
                    // Held on this thread: by the time it looks, its link is
                    // refused and the client is on another one, which is kept.
                    val first = async { runCatching { client.emit("thalovant.test.first") } }
                    val redial = launch {
                        until("the hub has the frame") { hub.refusedFrames.size == 2 }
                        val ended = (client.transport as HiveMindWssTransport).linkEnded()
                        while (!ended.isCompleted) Thread.sleep(5)
                        // Joined, not a nested runBlocking, which would run the send above meanwhile.
                        kotlin.concurrent.thread {
                            runBlocking {
                                client.connect()
                                client.emit("thalovant.test.second")
                            }
                        }.join()
                    }
                    assertIs<ThalovantClientKeyRejectedException>(first.await().exceptionOrNull())
                    redial.join()
                    assertNotNull(hub.sessions.single().awaitBus("thalovant.test.second"))
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a dial given up inside the window fails the send it carried`() {
        FakeHub().use { hub ->
            runBlocking {
                val client = ThalovantClient(hub.identity(), protocol = HubProtocol.WSS, noiseStore = HiveMindNoiseStore(hub.stateDir))
                try {
                    hub.offerKk = false
                    client.connect(10_000)
                    hub.dropAll()
                    until("the drop is noticed") { !client.transport.connected }
                    val dialling = launch(Dispatchers.Default) { client.connect(10_000) }
                    until("the second handshake ends") { client.transport.connected && client.transport.handshakeComplete }
                    val sending = async(Dispatchers.Default) { runCatching { client.emit("thalovant.test") } }
                    assertNotNull(newSession(hub).awaitBus("thalovant.test"))
                    dialling.cancel()
                    val failure = withTimeout(5_000) { sending.await() }.exceptionOrNull()
                    assertIs<ThalovantConnectionException>(failure)
                    assertFalse(failure is ThalovantNotSentException)
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a close long after the handshake is a drop, whoever gave up waiting before it`() {
        FakeHub().use { hub ->
            runBlocking {
                val client = eager(hub)
                try {
                    client.connect()
                    // Given up just as the window ends, while the verdict is being given.
                    val sending = launch(Dispatchers.Default) { client.emit("thalovant.test") }
                    delay(DEFAULT_ACCEPTANCE_WINDOW_MS + 8)
                    sending.cancel()
                    delay(500)
                    newSession(hub).socket.close(1000, null)
                    until("the close is read") { !client.transport.connected }
                    val later = runCatching { client.transport.emitBus("thalovant.test", EMPTY_JSON_OBJECT, EMPTY_JSON_OBJECT) }
                    assertIs<ThalovantNotSentException>(later.exceptionOrNull())
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a link still dialling is not confirmed by the time spent dialling`() {
        FakeHub().use { hub ->
            hub.handshakeDelayMs = 600
            hub.refuseNext.set(1)
            hub.refusalDelayMs = 300
            runBlocking {
                val client = eager(hub)
                try {
                    val dialling = launch(Dispatchers.Default) { runCatching { client.connect(10_000) } }
                    until("the dial has begun") { hub.attempts.get() == 1 }
                    val confirmed = runCatching { (client.transport as HiveMindWssTransport).confirm() }
                    assertFalse(confirmed.getOrDefault(false), "the hub had yet to refuse this link")
                    dialling.join()
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun `a refusal does not outlive its session`() {
        FakeHub().use { hub ->
            hub.refuseNext.set(1)
            hub.refusalReads = 2
            runBlocking {
                val client = eager(hub)
                client.connect()
                assertFailsWith<ThalovantClientKeyRejectedException> { client.emit("thalovant.test") }
                client.close()
                val later = assertFailsWith<ThalovantConnectionException> {
                    client.transport.emitBus("thalovant.test", EMPTY_JSON_OBJECT, EMPTY_JSON_OBJECT)
                }
                assertIs<ThalovantNotSentException>(later)
            }
        }
    }
}

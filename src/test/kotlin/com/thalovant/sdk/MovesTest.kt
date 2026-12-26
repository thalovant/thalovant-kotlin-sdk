package com.thalovant.sdk

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** [HubSession.run] follows a sleep and a new network instead of waiting for the ping. */
class MovesTest {

    private val look = 20L

    /** No probe and no second step of the ladder within a test: only a move explains a new link. */
    private val slow = HubSessionPolicy(retrySeconds = 30.0, retryCeilingSeconds = 120.0, probeSeconds = 60.0)
    private val elsewhere: InetAddress = InetAddress.getByName("198.51.100.7")

    /** One that moves, and sleeps, when the test says so. */
    private inner class Computer {
        @Volatile var address: InetAddress? = null
        @Volatile var wallMs = 0L
        val looks = AtomicInteger()
        fun moves(lookMs: Long = look) = Moves(lookMs, { wallMs }) { looks.incrementAndGet(); address to null }
    }

    /** A hub that answers a question when the test says so, and may be slow or fail to hang up. */
    private class Wire : HiveMindRuntimeTransport {
        @Volatile override var connected = false
        override val handshakeComplete: Boolean get() = connected
        @Volatile var closeError: Exception? = null
        val questions = CopyOnWriteArrayList<JsonObject>()
        val sent = CopyOnWriteArrayList<String>()
        private val listeners = CopyOnWriteArrayList<(ThalovantEvent) -> Unit>()
        override suspend fun connect(timeoutMs: Long) { connected = true }
        override suspend fun disconnect() {
            closeError?.let { closeError = null; throw it }
            connected = false
        }
        override suspend fun emitBus(eventType: String, data: JsonObject, context: JsonObject) {
            if (eventType == ThalovantEvents.RECOGNIZER_LOOP_UTTERANCE) questions += context else sent += eventType
        }
        override fun addBusListener(listener: (ThalovantEvent) -> Unit): ThalovantSubscription {
            listeners += listener
            return ThalovantSubscription { listeners -= listener }
        }
        fun answer(question: Int) {
            val spoken = ThalovantEvent(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "answered") }, questions[question])
            listeners.forEach { it(spoken) }
        }
    }

    private inner class Link(policy: HubSessionPolicy = slow, private val fails: () -> Boolean = { false },
        private val dialling: suspend () -> Unit = {}) {
        val built = CopyOnWriteArrayList<Wire>()
        val tries = AtomicInteger()
        val session = HubSession(
            connect = {
                tries.incrementAndGet()
                dialling()
                if (fails()) throw ThalovantConnectionException("no way out")
                val wire = Wire()
                ThalovantClient(identity, transport = wire, replySettleMs = 0, emptyReplyWaitMs = 0)
                    .also { it.connect(); built += wire }
            },
            policy = policy,
            warm = false,
        )

        fun run(scope: CoroutineScope, moves: Moves): Job = scope.launch(Dispatchers.Default) { session.runWatching(moves) }

        fun up(links: Int): Boolean = built.size == links && session.connected.value

        /** [HubSession.close] ends the loop at once, and with it the looks. */
        suspend fun end(running: Job, computer: Computer) {
            session.close()
            withTimeout(2_000) { running.join() }
            val looks = computer.looks.get()
            delay(look * 5)
            assertEquals(looks, computer.looks.get())
        }
    }

    private val identity = ThalovantIdentity(buildJsonObject {
        put("access_key", "access")
        put("password", "password")
        put("site_id", "site")
        put("default_master", "wss://hub.example")
    })

    private suspend fun eventually(predicate: () -> Boolean) {
        withTimeout(5_000) { while (!predicate()) delay(5) }
    }

    @Test
    fun `a link the computer moved away from is replaced once`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        val states = CopyOnWriteArrayList<Boolean>()
        val watching = launch(Dispatchers.Unconfined) { link.session.connected.collect { states += it } }
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        delay(look * 5)
        assertEquals(1, link.built.size)

        computer.address = elsewhere
        eventually { link.up(2) }
        assertFalse(link.built[0].connected, "the old link is closed")
        delay(look * 10)
        assertEquals(2, link.built.size)
        assertEquals(listOf(false, true, false, true), states.toList())
        watching.cancel()
        link.end(running, computer)
    }

    @Test
    fun `a link opened before run is watched too`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        link.session.connect()
        val running = link.run(this, computer.moves())
        eventually { computer.looks.get() > 2 }
        assertEquals(1, link.built.size)
        computer.address = elsewhere
        eventually { link.up(2) }
        link.end(running, computer)
    }

    @Test
    fun `a sleep the probe wakes from first is still seen`(): Unit = runBlocking {
        // After a sleep every timer is due at once: the first one must not hide the others.
        val computer = Computer()
        val link = Link(slow.copy(probeSeconds = 0.2))
        // The look would end long after the probe.
        val running = link.run(this, computer.moves(lookMs = 30_000))
        eventually { link.up(1) && computer.looks.get() >= 3 }
        delay(20)
        computer.wallMs += 3_600_000
        eventually { link.up(2) }
        delay(500)
        assertEquals(2, link.built.size)
        link.end(running, computer)
    }

    @Test
    fun `a link is not taken from under a question, and replies go out beside it`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        val wire = link.built[0]
        val first = async(Dispatchers.Default) { link.session.ask("one", timeoutMs = 30_000) }
        eventually { wire.questions.size == 1 }
        val second = async(Dispatchers.Default) { link.session.ask("two", timeoutMs = 30_000) }

        computer.address = elsewhere
        delay(look * 5)
        // What the hub asks meanwhile can be part of the answer.
        withTimeout(1_000) { link.session.reply(ThalovantEvent("ask"), "ask.response") }
        assertEquals(listOf("ask.response"), wire.sent.toList())
        assertTrue(link.up(1) && wire.connected && first.isActive)

        wire.answer(0)
        assertEquals("answered", first.await().text)
        // The second one had its turn asked for before the move, and gets it on whichever link is up.
        eventually { link.built.sumOf { it.questions.size } == 2 }
        if (wire.questions.size == 2) wire.answer(1) else link.built[1].answer(0)
        assertEquals("answered", second.await().text)
        eventually { link.up(2) }
        assertFalse(wire.connected)
        delay(look * 5)
        assertEquals(2, link.built.size)
        link.end(running, computer)
    }

    @Test
    fun `close ends run at once while the link waits for a question to be over`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        val asking = async(Dispatchers.Default) { link.session.ask("one", timeoutMs = 30_000) }
        eventually { link.built[0].questions.size == 1 }
        computer.address = elsewhere
        delay(look * 5)
        val closing = launch(Dispatchers.Default) { link.session.close() }
        withTimeout(1_000) { running.join() }
        assertTrue(asking.isActive)
        link.built[0].answer(0)
        assertEquals("answered", asking.await().text)
        withTimeout(1_000) { closing.join() }
        assertEquals(1, link.built.size)
    }

    @Test
    fun `a link that fails to close does not end run`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        link.built[0].closeError = java.io.IOException("disconnect unconfirmed")
        computer.address = elsewhere
        eventually { link.up(2) }
        assertFalse(link.built[0].connected, "closed before the next dial")
        link.end(running, computer)
    }

    /** Passes connections on to [port], until [mute]: then those of before stay open and carry nothing, as after a new network. */
    private class Proxy(private val port: Int) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val connections = AtomicInteger()
        @Volatile private var muted = 0
        val address = "ws://127.0.0.1:${listener.localPort}"

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val near = listener.accept()
                        val far = Socket(InetAddress.getLoopbackAddress(), port)
                        val number = connections.incrementAndGet()
                        sockets += listOf(near, far)
                        pump(near, far, number)
                        pump(far, near, number)
                    }
                }
            }
        }

        private fun pump(from: Socket, to: Socket, number: Int) = thread(isDaemon = true) {
            runCatching {
                val buffer = ByteArray(65_536)
                while (true) {
                    val read = from.getInputStream().read(buffer)
                    if (read < 0) break
                    if (number > muted) to.getOutputStream().run { write(buffer, 0, read); flush() }
                }
            }
            if (number > muted) runCatching { to.close() }
        }

        fun mute() { muted = connections.get() }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `an old link that went silent does not hold the new one up`(): Unit = runBlocking {
        FakeHub().use { hub ->
            Proxy(URI(hub.identity().defaultMaster).port).use { proxy ->
                hub.onQuestion = { peer, context ->
                    peer.sendBus(ThalovantEvents.SPEAK, buildJsonObject { put("utterance", "answered") }, context)
                }
                val identity = ThalovantIdentity(JsonObject(hub.identity().asJson(true) + ("default_master" to JsonPrimitive(proxy.address))))
                val session = HubSession(connect = {
                    ThalovantClient(identity, protocol = HubProtocol.WSS, replySettleMs = 10, noiseStore = HiveMindNoiseStore(hub.stateDir))
                        .also { it.connect(10_000) }
                }, policy = slow, warm = false)
                val computer = Computer()
                val running = launch(Dispatchers.Default) { session.runWatching(computer.moves()) }
                eventually { session.connected.value && hub.sessions.size == 1 }

                proxy.mute()
                val moved = System.nanoTime()
                computer.address = elsewhere
                eventually { session.connected.value && hub.attempts.get() == 2 }
                val tookMs = (System.nanoTime() - moved) / 1_000_000
                assertTrue(tookMs < 3_000, "a new link after $tookMs ms")
                assertEquals("KKpsk0", hub.patternsChosen.last())
                assertEquals("answered", session.ask("hello", timeoutMs = 5_000).text)
                session.close()
                withTimeout(2_000) { running.join() }
            }
        }
    }

    @Test
    fun `a reply the hub had not confirmed fails when its link is left`(): Unit = runBlocking {
        FakeHub().use { hub ->
            // No window in connect(): the reply waits for the hub's verdict itself.
            val session = HubSession(connect = {
                val store = HiveMindNoiseStore(hub.stateDir)
                ThalovantClient(hub.identity(), transport = HiveMindWssTransport(hub.identity(), noiseStore = store, acceptanceWindowMs = 0))
                    .also { it.connect(10_000) }
            }, policy = slow, warm = false)
            val computer = Computer()
            session.connect()
            val running = launch(Dispatchers.Default) { session.runWatching(computer.moves()) }
            val replying = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { session.reply(ThalovantEvent("ask"), "ask.response") }
            }
            computer.address = elsewhere
            assertIs<ThalovantConnectionException>(replying.await().exceptionOrNull())
            eventually { session.connected.value && hub.attempts.get() == 2 }
            session.close()
            withTimeout(2_000) { running.join() }
        }
    }

    @Test
    fun `a new network is tried at once`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link(fails = { computer.address == null })
        val running = link.run(this, computer.moves())
        eventually { link.tries.get() == 1 }
        delay(look * 5)
        assertEquals(1, link.tries.get(), "the ladder's first step is 30 s")

        computer.address = elsewhere
        eventually { link.up(1) }
        assertEquals(2, link.tries.get())
        link.end(running, computer)
    }

    @Test
    fun `a link another call brought up during a wait is watched`(): Unit = runBlocking {
        val computer = Computer()
        var offline = true
        val link = Link(fails = { offline })
        val running = link.run(this, computer.moves())
        eventually { link.tries.get() == 1 }
        delay(look * 2)
        offline = false
        link.session.connect()
        delay(look * 5)
        assertTrue(link.up(1))
        computer.address = elsewhere
        eventually { link.up(2) }
        link.end(running, computer)
    }

    @Test
    fun `a move starts the ladder afresh and leaves the refusal clock`() {
        val supervisor = LinkSupervisor()
        val waits = listOf(0.0, 10.0, 30.0).map { supervisor.after(LinkOutcome.REFUSED, it).waitSeconds }
        assertEquals(listOf(10.0, 20.0, 40.0), waits)
        supervisor.moved()
        assertEquals(10.0, supervisor.after(LinkOutcome.REFUSED, 70.0).waitSeconds)
        assertEquals(LinkAction.GIVE_UP, supervisor.after(LinkOutcome.REFUSED, 600.0).action)
    }

    @Test
    fun `another address is a move and is told once`(): Unit = runBlocking {
        val computer = Computer()
        val moves = computer.moves()
        suspend fun moved() = moves.during(look * 5) { awaitCancellation() }
        moves.settle()
        assertFalse(moved())
        // Between two waits, too: run() looks at no address while it dials.
        computer.address = elsewhere
        assertTrue(moved())
        assertFalse(moved())
        computer.address = null
        moves.settle()
        assertFalse(moved())
    }

    @Test
    fun `whatever ends the wait, a sleep is told`(): Unit = runBlocking {
        val computer = Computer()
        val moves = computer.moves(lookMs = 30_000)
        moves.settle()
        assertFalse(moves.during(60_000) { computer.wallMs += SLEPT_MS }, "20 s is not a sleep yet")
        assertTrue(moves.during(60_000) { computer.wallMs += SLEPT_MS + 1 })
        val ended = CompletableDeferred<Unit>()
        launch { delay(20); computer.wallMs += 3_600_000 }
        assertTrue(moves.during(100) { ended.await() })
    }

    @Test
    fun `a long dial is not a sleep`(): Unit = runBlocking {
        var wallMs = 0L
        val moves = Moves(look, { wallMs += 5_000; wallMs }) { null to null }
        moves.settle()
        moves.dialling { while (wallMs < SLEPT_MS * 5) delay(look) }
        assertFalse(moves.during(look) {})
    }

    @Test
    fun `a link the computer slept through the dial of is replaced once`(): Unit = runBlocking {
        val computer = Computer()
        val dial = CompletableDeferred<Unit>()
        val link = Link(dialling = { dial.await() })
        val running = link.run(this, computer.moves())
        eventually { link.tries.get() == 1 }
        computer.wallMs += 3_600_000
        dial.complete(Unit)
        eventually { link.up(2) }
        delay(look * 5)
        assertEquals(2, link.built.size)
        link.end(running, computer)
    }

    @Test
    fun `a dial that failed over a sleep is tried again at once`(): Unit = runBlocking {
        val computer = Computer()
        val dial = CompletableDeferred<Unit>()
        var tries = 0
        val link = Link(fails = { tries == 1 }, dialling = { tries++; dial.await() })
        val running = link.run(this, computer.moves())
        eventually { tries == 1 }
        computer.wallMs += 3_600_000
        dial.complete(Unit)
        eventually { link.up(1) }
        assertEquals(2, tries)
        link.end(running, computer)
    }

    @Test
    fun `a reply does not bring back a client the session left`(): Unit = runBlocking {
        val wire = Wire()
        val client = ThalovantClient(identity, transport = wire).also { it.connect() }
        client.drop()
        assertFailsWith<ThalovantConnectionException> {
            client.reply(ThalovantEvent("ask"), "ask.response", JsonObject(emptyMap()), JsonObject(emptyMap()), dials = false)
        }
        assertFalse(wire.connected)
        assertTrue(wire.sent.isEmpty())
    }

    @Test
    fun `looking up the way out never fails`() {
        // Nothing on which address: this machine may move between two looks.
        val here = ownAddresses()
        for (address in listOfNotNull(here.first, here.second)) assertFalse(address.isAnyLocalAddress)
    }
}

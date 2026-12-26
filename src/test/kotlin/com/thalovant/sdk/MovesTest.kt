package com.thalovant.sdk

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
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
        fun moves(lookMs: Long = look) = Moves(lookMs, { wallMs }) { (address to null).also { looks.incrementAndGet() } }
    }

    /** A hub that answers a question when the test says so, and may be slow or fail to hang up. */
    private class Wire : HiveMindRuntimeTransport {
        @Volatile override var connected = false
        override val handshakeComplete: Boolean get() = connected
        @Volatile var closeError: Exception? = null

        /** Holds the close until it completes. */
        @Volatile var closeHold: CompletableDeferred<Unit>? = null
        @Volatile var closeCancelled = false
        val heardBy: Int get() = listeners.size

        /** Holds what is sent until it completes. */
        @Volatile var hold: CompletableDeferred<Unit>? = null
        val questions = CopyOnWriteArrayList<JsonObject>()
        val sent = CopyOnWriteArrayList<String>()
        private val listeners = CopyOnWriteArrayList<(ThalovantEvent) -> Unit>()
        override suspend fun connect(timeoutMs: Long) { connected = true }
        override suspend fun disconnect() {
            closeError?.let { closeError = null; throw it }
            try {
                closeHold?.await()
            } catch (cancelled: CancellationException) {
                closeCancelled = true
                throw cancelled
            }
            connected = false
        }
        override suspend fun emitBus(eventType: String, data: JsonObject, context: JsonObject) {
            if (eventType == ThalovantEvents.RECOGNIZER_LOOP_UTTERANCE) { questions += context; return }
            sent += eventType
            hold?.await()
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
        private val dialling: suspend () -> Unit = {}, private val refuses: () -> Boolean = { false },
        clock: () -> Double = { System.nanoTime() / 1e9 }) {
        val built = CopyOnWriteArrayList<Wire>()
        val clients = CopyOnWriteArrayList<ThalovantClient>()
        val tries = AtomicInteger()

        /** Attempts that failed, counted as they do. */
        val failures = AtomicInteger()
        val session = HubSession(
            connect = {
                tries.incrementAndGet()
                dialling()
                if (refuses() || fails()) {
                    failures.incrementAndGet()
                    throw if (refuses()) ThalovantIdentityException("not admitted") else ThalovantConnectionException("no way out")
                }
                val wire = Wire()
                ThalovantClient(identity, transport = wire, replySettleMs = 0, emptyReplyWaitMs = 0)
                    .also { it.connect(); built += wire; clients += it }
            },
            policy = policy,
            clock = clock,
            warm = false,
        )

        fun run(scope: CoroutineScope, moves: Moves): Job = scope.launch(Dispatchers.Default) { session.runWatching(moves) }

        /** The one link stays over the next looks. */
        suspend fun keptOver(computer: Computer) {
            val looks = computer.looks.get()
            eventually { computer.looks.get() >= looks + 4 }
            assertEquals(1, built.size)
            assertTrue(built[0].connected)
        }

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

    @Test
    fun `close cancels the close of an old link that never ends`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        link.session.leftCloseMs = 200
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        val old = link.built[0]
        old.closeHold = CompletableDeferred()
        computer.address = elsewhere
        eventually { !link.session.held }
        // Lets go of the session's turn once the close is over, without a link.
        val asking = async(Dispatchers.Default) { runCatching { link.session.ask("one", timeoutMs = 30_000) } }
        delay(look * 5)
        assertFalse(old.closeCancelled)

        withTimeout(2_000) { link.session.close() }
        assertTrue(old.closeCancelled, "the close itself, not only the wait for it")
        withTimeout(2_000) { running.join() }
        assertIs<IllegalStateException>(asking.await().exceptionOrNull())
        assertEquals(1, link.built.size)
    }

    @Test
    fun `close cancels the close of an old link that began after it`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        link.session.leftCloseMs = 200
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        val old = link.built[0]
        old.closeHold = CompletableDeferred()
        val asking = async(Dispatchers.Default) { link.session.ask("one", timeoutMs = 30_000) }
        eventually { old.questions.size == 1 }
        old.connected = false
        delay(600) // run() has seen it, and waits for the question to be over
        val closing = launch(Dispatchers.Default) { link.session.close() }
        delay(look * 5)
        old.answer(0)
        assertEquals("answered", asking.await().text)
        withTimeout(2_000) { closing.join() }
        assertTrue(old.closeCancelled)
        withTimeout(2_000) { running.join() }
    }

    @Test
    fun `a link left behind reaches no handler while it closes`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        val off = link.session.on(ThalovantEvents.SPEAK) {}
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        val old = link.built[0]
        val kept = old.heardBy
        val closed = CompletableDeferred<Unit>().also { old.closeHold = it }
        computer.address = elsewhere
        eventually { !link.session.held }
        assertEquals(kept - 1, old.heardBy)
        off.close()
        closed.complete(Unit)
        eventually { link.up(2) }
        assertEquals(kept - 1, link.built[1].heardBy)
        link.end(running, computer)
    }

    @Test
    fun `a link is not taken from under an emit`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link()
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        val sent = CompletableDeferred<Unit>().also { link.built[0].hold = it }
        val sending = async(Dispatchers.Default) { link.session.emit("speak") }
        eventually { link.built[0].sent.size == 1 }
        computer.address = elsewhere
        link.keptOver(computer)
        assertTrue(sending.isActive)
        sent.complete(Unit)
        sending.await()
        eventually { link.up(2) }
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
            eventually { computer.looks.get() >= 1 }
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
        eventually { link.failures.get() == 1 }
        offline = false
        link.session.connect()
        assertEquals(1, link.built.size)
        computer.address = elsewhere
        eventually { link.up(2) }
        link.end(running, computer)
    }

    @Test
    fun `a link another call brought up after the move is kept`(): Unit = runBlocking {
        val computer = Computer()
        var offline = true
        val link = Link(slow.copy(probeSeconds = 0.05), fails = { offline })
        // No look of the watcher's own, which would dial before the other call.
        val running = link.run(this, computer.moves(lookMs = 30_000))
        eventually { link.failures.get() == 1 }
        offline = false
        computer.address = elsewhere
        link.session.connect()
        link.keptOver(computer)

        // Only a move after its dial leaves it behind.
        computer.address = null
        eventually { link.up(2) }
        link.end(running, computer)
    }

    @Test
    fun `a link a question brought up after the move is kept`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link(slow.copy(probeSeconds = 0.05))
        val running = link.run(this, computer.moves(lookMs = 30_000))
        eventually { link.up(1) }
        val wire = link.built[0]
        val asking = async(Dispatchers.Default) { link.session.ask("one", timeoutMs = 30_000) }
        eventually { wire.questions.size == 1 }
        computer.address = elsewhere
        // As a question does whose link went before it was sent.
        wire.connected = false
        link.clients[0].openLink()
        wire.answer(0)
        assertEquals("answered", asking.await().text)
        link.keptOver(computer)

        computer.address = null
        eventually { link.up(2) }
        link.end(running, computer)
    }

    @Test
    fun `a link a question brought up again is not dropped after it`(): Unit = runBlocking {
        val computer = Computer()
        val link = Link(slow.copy(probeSeconds = 0.05))
        val running = link.run(this, computer.moves())
        eventually { link.up(1) }
        val wire = link.built[0]
        val asking = async(Dispatchers.Default) { link.session.ask("one", timeoutMs = 30_000) }
        eventually { wire.questions.size == 1 }
        wire.connected = false
        delay(look * 10) // run() sees the drop, and waits for the question to be over
        link.clients[0].openLink()
        wire.answer(0)
        assertEquals("answered", asking.await().text)
        link.keptOver(computer)
        link.end(running, computer)
    }

    @Test
    fun `the transport tells of each dial`(): Unit = runBlocking {
        FakeHub().use { hub ->
            val transport = HiveMindWssTransport(hub.identity(), noiseStore = HiveMindNoiseStore(hub.stateDir))
            val client = ThalovantClient(hub.identity(), transport = transport)
            val dials = AtomicInteger()
            client.beforeDial = { dials.incrementAndGet() }
            client.connect(10_000)
            client.connect(10_000)
            assertEquals(1, dials.get())
            client.drop()
            client.connect(10_000)
            assertEquals(2, dials.get())
            client.close()
        }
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
    fun `only a move after the dial began leaves a link behind`(): Unit = runBlocking {
        val computer = Computer()
        val moves = computer.moves()
        moves.look()
        moves.look()
        assertFalse(moves.leftBehind)
        computer.address = elsewhere
        moves.look()
        moves.look()
        assertTrue(moves.leftBehind)
        assertEquals(1, moves.seen.value, "told once")
        moves.dialling()
        assertFalse(moves.leftBehind)
        // One the dial is the first to see is one before it.
        computer.address = null
        moves.dialling()
        assertFalse(moves.leftBehind)
    }

    @Test
    fun `two looks far apart had a sleep between`(): Unit = runBlocking {
        val computer = Computer()
        val moves = computer.moves()
        moves.look()
        computer.wallMs += SLEPT_MS
        moves.look()
        assertFalse(moves.leftBehind, "20 s is not a sleep yet")
        computer.wallMs += SLEPT_MS + 1
        moves.look()
        assertTrue(moves.leftBehind)
    }

    @Test
    fun `a long dial is not a sleep`(): Unit = runBlocking {
        val computer = Computer()
        val dial = CompletableDeferred<Unit>()
        val link = Link(dialling = { dial.await() })
        // Every look is five seconds after the last one.
        val wallMs = AtomicLong()
        val running = link.run(this, Moves(look, { wallMs.addAndGet(5_000) }) { null to null })
        eventually { link.tries.get() == 1 }
        val began = wallMs.get()
        eventually { wallMs.get() > began + SLEPT_MS * 3 }
        dial.complete(Unit)
        eventually { link.up(1) }
        delay(look * 5)
        assertEquals(1, link.built.size)
        link.end(running, computer)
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
    fun `a dial that ends the session ends it after a move too`(): Unit = runBlocking {
        val computer = Computer()
        val dial = CompletableDeferred<Unit>()
        val link = Link(dialling = { dial.await(); throw ThalovantHubIdentityChangedException("another key") })
        val running = async(Dispatchers.Default) { runCatching { link.session.runWatching(computer.moves()) } }
        eventually { link.tries.get() == 1 }
        computer.address = elsewhere
        val looks = computer.looks.get()
        eventually { computer.looks.get() >= looks + 3 }
        dial.complete(Unit)
        assertIs<ThalovantHubIdentityChangedException>(withTimeout(2_000) { running.await() }.exceptionOrNull())
        assertEquals(1, link.tries.get())
        link.session.close()
    }

    @Test
    fun `a move starts the ladder of warm afresh too`(): Unit = runBlocking {
        val computer = Computer()
        var now = 0.0
        val link = Link(fails = { true }, clock = { now })
        val running = link.run(this, computer.moves())
        eventually { link.session.retryAt == 30.0 }
        now = 1_000.0
        computer.address = elsewhere
        eventually { link.session.retryAt > 1_000 }
        assertEquals(1_030.0, link.session.retryAt, "one failure since the move")
        link.end(running, computer)
    }

    @Test
    fun `a reply on a link left behind does not end the refusals of the next`(): Unit = runBlocking {
        val computer = Computer()
        var now = 0.0
        var refuses = false
        val link = Link(refuses = { refuses }, clock = { now })
        val running = async(Dispatchers.Default) { runCatching { link.session.runWatching(computer.moves()) } }
        eventually { link.up(1) }
        val written = CompletableDeferred<Unit>()
        link.built[0].hold = written
        val replying = async(Dispatchers.Default) { link.session.reply(ThalovantEvent("ask"), "ask.response") }
        eventually { link.built[0].sent.size == 1 }
        refuses = true
        computer.address = elsewhere
        eventually { link.tries.get() == 2 }
        // The next attempt says that the refusal of this one was counted.
        computer.address = InetAddress.getByName("198.51.100.8")
        eventually { link.tries.get() == 3 }
        written.complete(Unit)
        replying.await()

        now = slow.refusalGraceSeconds + 1
        computer.address = null
        assertIs<ThalovantIdentityException>(withTimeout(5_000) { running.await() }.exceptionOrNull())
        link.session.close()
    }

    @Test
    fun `a reply that had to connect does not bring back a client the session left`(): Unit = runBlocking {
        val computer = Computer()
        val dial = CompletableDeferred<Unit>()
        val link = Link(dialling = { dial.await() })
        val thread = Executors.newSingleThreadExecutor()
        val replying = async(thread.asCoroutineDispatcher()) {
            runCatching { link.session.reply(ThalovantEvent("ask"), "ask.response") }
        }
        eventually { link.tries.get() == 1 }
        // The reply cannot go on before the link it made is left.
        val left = CountDownLatch(1)
        thread.execute { left.await() }
        try {
            dial.complete(Unit)
            eventually { link.up(1) }
            val running = link.run(this, computer.moves())
            eventually { computer.looks.get() >= 1 }
            computer.address = elsewhere
            eventually { link.up(2) }
            left.countDown()
            assertIs<ThalovantConnectionException>(replying.await().exceptionOrNull())
            assertFalse(link.built[0].connected)
            link.end(running, computer)
        } finally {
            left.countDown()
            thread.shutdown()
        }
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

package com.thalovant.sdk

import kotlinx.coroutines.ensureActive

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** Handle returned by listener registrations; close it to unsubscribe. */
public class ThalovantSubscription internal constructor(private val closeFn: () -> Unit) : AutoCloseable {
    override fun close(): Unit = closeFn()
    public fun unsubscribe(): Unit = close()
}

/** Minimal runtime transport contract used by [ThalovantClient]. */
public interface HiveMindRuntimeTransport {
    public val connected: Boolean
    public val handshakeComplete: Boolean
    public val connectionInfo: ThalovantConnectionInfo get() = ThalovantConnectionInfo(
        phase = if (handshakeComplete && connected) "ready" else if (connected) "handshake" else "idle",
    )
    public fun addHiveMessageListener(listener: (JsonObject) -> Unit): ThalovantSubscription =
        throw ThalovantRuntimeException("This transport does not support HiveMind query frames.")
    public suspend fun sendHiveFrame(message: JsonObject): Unit =
        throw ThalovantRuntimeException("This transport does not support HiveMind query frames.")
    public suspend fun connect(timeoutMs: Long = 6000)
    public suspend fun disconnect()
    public suspend fun emitBus(eventType: String, data: JsonObject, context: JsonObject)
    public fun addBusListener(listener: (ThalovantEvent) -> Unit): ThalovantSubscription
}

/** HiveMind v3 WSS transport. Only an authenticated Noise session accepts bus traffic. */
public class HiveMindWssTransport(
    public val identity: ThalovantIdentity,
    public val userAgent: String = DEFAULT_USER_AGENT,
    httpClient: OkHttpClient? = null,
    private val noiseStore: HiveMindNoiseStore = HiveMindNoiseStore.forIdentity(identity),
    /**
     * How long to let a hub refuse this client after the handshake, before
     * [connect] reports the connection ready.
     *
     * **This window is the only proof of acceptance the protocol offers.** In
     * XXpsk2 this side's static key travels in the *last* handshake message,
     * so the hub judges it after there is nothing left for it to send. It
     * answers a key it accepts with silence -- there is no frame that means
     * yes -- and a contradicted TOFU pin by closing the socket.
     *
     * Without the window, [connect] returned success the instant it had
     * written that last message, and the refusal arrived milliseconds later
     * as an ordinary close on a connection the caller had already been told
     * was ready. Nothing raised, nothing to show anybody: a phone whose
     * connection had been re-paired onto it waited on its hub for ever,
     * reconnecting on every probe and being refused invisibly each time. It
     * is the difference between an error and a mystery.
     *
     * Paid once per connection and only when the hub is happy -- a refusal
     * ends the wait early. A refusal slower than this is not misreported,
     * only noticed on the next probe, which is where it was noticed before.
     *
     * This is [connect]'s wait only. With zero, or a window shorter than the
     * default, [connect] returns before the hub's answer is known, and the
     * first send waits for the rest of the default window instead: see
     * [sendHiveFrame].
     */
    private val acceptanceWindowMs: Long = DEFAULT_ACCEPTANCE_WINDOW_MS,
    /**
     * Whether a plain `ws://` link may be dialled to a host that is not this
     * machine. False unless the caller says otherwise.
     *
     * The access key is sent in the link's address, so on `ws://` anyone
     * between this program and the hub reads it. A `ws://` link is therefore
     * dialled only to `localhost`, `127.0.0.0/8` and `::1`, which never leave
     * the machine; to any other host [endpoint] and [connect] throw
     * [ThalovantCleartextRefusedException]. Set this to true for a hub on a network
     * you trust, such as one on your own LAN that has no certificate. `wss://`
     * is never affected.
     *
     * A `ws://` link to this machine is dialled without the system's proxy,
     * which would receive the key. That holds for an `httpClient` you pass in
     * too, unless you set a proxy on it with [OkHttpClient.Builder.proxy].
     */
    public val allowCleartext: Boolean = false,
) : HiveMindRuntimeTransport {
    /**
     * The constructor as it was before [acceptanceWindowMs] existed (0.7.12
     * and earlier), with the default window.
     *
     * Adding a parameter to a Kotlin constructor removes its old JVM
     * signatures: the four-argument one Java calls, and the defaults bridge a
     * Kotlin caller compiled against it calls. Both stopped linking in 0.7.13.
     * This brings them back. Kotlin source is unaffected: a call that leaves
     * the window out resolves here, which passes the same default.
     */
    public constructor(
        identity: ThalovantIdentity,
        userAgent: String = DEFAULT_USER_AGENT,
        httpClient: OkHttpClient? = null,
        noiseStore: HiveMindNoiseStore = HiveMindNoiseStore.forIdentity(identity),
    ) : this(identity, userAgent, httpClient, noiseStore, DEFAULT_ACCEPTANCE_WINDOW_MS, false)

    /**
     * The constructor as it was before [allowCleartext] existed (0.13.0 and
     * earlier), which refuses `ws://` to another machine.
     *
     * Kept for the same reason as the one above: the new parameter removed
     * this JVM signature and its defaults bridge. A Kotlin call that leaves
     * [allowCleartext] out resolves here or above, and gets false.
     */
    public constructor(
        identity: ThalovantIdentity,
        userAgent: String = DEFAULT_USER_AGENT,
        httpClient: OkHttpClient? = null,
        noiseStore: HiveMindNoiseStore = HiveMindNoiseStore.forIdentity(identity),
        acceptanceWindowMs: Long = DEFAULT_ACCEPTANCE_WINDOW_MS,
    ) : this(identity, userAgent, httpClient, noiseStore, acceptanceWindowMs, false)

    /**
     * A transport whose every connection gives the hub the same session id;
     * see [hubSessionId]. Throws [IllegalArgumentException] for an id a hub
     * could not use.
     */
    public constructor(
        identity: ThalovantIdentity,
        userAgent: String = DEFAULT_USER_AGENT,
        httpClient: OkHttpClient? = null,
        noiseStore: HiveMindNoiseStore = HiveMindNoiseStore.forIdentity(identity),
        acceptanceWindowMs: Long = DEFAULT_ACCEPTANCE_WINDOW_MS,
        hubSessionId: String,
    ) : this(identity, userAgent, httpClient, noiseStore, acceptanceWindowMs, false) {
        this.hubSessionId = checkedHubSessionId(hubSessionId)
    }

    /**
     * A transport with a kept session id ([hubSessionId]) that also says
     * whether a plain `ws://` link may leave this machine ([allowCleartext]).
     * Throws [IllegalArgumentException] for an id a hub could not use.
     */
    public constructor(
        identity: ThalovantIdentity,
        userAgent: String = DEFAULT_USER_AGENT,
        httpClient: OkHttpClient? = null,
        noiseStore: HiveMindNoiseStore = HiveMindNoiseStore.forIdentity(identity),
        acceptanceWindowMs: Long = DEFAULT_ACCEPTANCE_WINDOW_MS,
        hubSessionId: String,
        allowCleartext: Boolean,
    ) : this(identity, userAgent, httpClient, noiseStore, acceptanceWindowMs, allowCleartext) {
        this.hubSessionId = checkedHubSessionId(hubSessionId)
    }

    /**
     * The session id every connection of this transport gives the hub, or null
     * when each takes a new one. A hub sends what it has to say later, such as
     * a reminder, to the connection that asked, by a name made of [userAgent]
     * and this id: with both kept, it still arrives after a reconnect.
     */
    public var hubSessionId: String? = null
        private set

    private val client: OkHttpClient = httpClient ?: defaultClient
    private val listeners = CopyOnWriteArrayList<(ThalovantEvent) -> Unit>()
    private val hiveListeners = CopyOnWriteArrayList<(JsonObject) -> Unit>()

    /**
     * Held on the transport and not on a connection, so a reconnect -- which
     * replaces the socket -- keeps its subscribers.
     */
    private val binaryListeners = CopyOnWriteArrayList<(ThalovantBinary) -> Unit>()
    private var connectStartedNs: Long? = null
    private var connectDurationMs: Double? = null
    private var phase = "idle"
    override val connectionInfo: ThalovantConnectionInfo get() = synchronized(sendLock) {
        ThalovantConnectionInfo(phase, connectDurationMs, if (lastError != null) "HiveMind WSS connection failed." else null)
    }
    override fun addHiveMessageListener(listener: (JsonObject) -> Unit): ThalovantSubscription {
        hiveListeners.add(listener)
        return ThalovantSubscription { hiveListeners.remove(listener) }
    }

    /** Listen for binary frames: speech a hub rendered, and files. */
    public fun addBinaryListener(listener: (ThalovantBinary) -> Unit): ThalovantSubscription {
        binaryListeners.add(listener)
        return ThalovantSubscription { binaryListeners.remove(listener) }
    }

    /**
     * Sends one frame, and returns once the hub is known to hold the session
     * it went out on.
     *
     * The frame is written at once. If the hub has not accepted this
     * connection yet -- another call is still dialling it, or [connect] was
     * told not to wait -- this then waits for the first of: a frame from the
     * hub, the link still open [DEFAULT_ACCEPTANCE_WINDOW_MS] after the
     * handshake, or the link's end. A KK handshake is an acceptance already.
     *
     * Throws what the hub's refusal says ([ThalovantClientKeyRejectedException]
     * after XX, [ThalovantIdentityException] otherwise), and
     * [ThalovantConnectionException] when the link ended for another reason.
     * [disconnect] ends the wait without an error, unless the hub had refused
     * before it. The frame is never written twice.
     */
    override suspend fun sendHiveFrame(message: JsonObject) {
        val caller = kotlinx.coroutines.currentCoroutineContext()
        // Waiting behind another frame can be cancelled: a message still
        // queued is withdrawn whole, and the link is left exactly as it was --
        // no close, no error recorded against it. Once its turn has come the
        // write is not: half a frame, or a nonce spent and never sent, would
        // break the Noise stream for every frame after it.
        // A question's turn also ends with its time; see [SendPlace].
        val place = caller[SendPlace]
        val sentOn = if (place == null) sendQueue.withLock { sendHiveMessageChecked(message, true) { caller.ensureActive() } }
            else place.inTurn(sendQueue) { sendHiveMessageChecked(message, true) { caller.ensureActive(); place.admit() } }
        // The link of the write, not whichever is current by now: a close, a
        // disconnect or a redial may have moved the transport on already.
        settle(sentOn)
    }

    /** The turn of each application frame; see [sendHiveFrame]. */
    internal val sendQueue = Mutex()

    private var socket: WebSocket? = null
    private var serverHello: JsonObject? = null
    private var noiseHandshake: NoiseHandshake? = null
    private var noiseSession: NoiseSession? = null
    private val sendLock = Any()
    private val connectMutex = Mutex()
    private var generation = 0L
    private var cachedPsk: Pair<String, ByteArray>? = null

    private fun resetSession() {
        connected = false
        handshakeComplete = false
        serverHello = null
        noiseHandshake = null
        noiseSession = null
    }

    @Volatile
    override var connected: Boolean = false
        private set

    @Volatile
    override var handshakeComplete: Boolean = false
        private set

    @Volatile
    public var lastError: Throwable? = null
        private set

    private var opened = CompletableDeferred<Unit>()
    private var handshake = CompletableDeferred<Unit>()

    /**
     * What is known of one connection: whether the hub kept it, and why it
     * ended. A redial makes a new one, so a call still waiting on an earlier
     * connection reads that one's verdict and never a later one's. Changed
     * under [sendLock].
     */
    private class Link {
        /**
         * Completed with the reason this connection ended, if it ended.
         *
         * Separate from [handshake] because the case that matters is a close
         * arriving *after* the handshake succeeded -- which is how a hub says
         * it did not accept this client's static key, and which [handshake]
         * can no longer report, having already been completed.
         */
        val ended = CompletableDeferred<Throwable>()

        /**
         * Completed once the hub is known to hold this session: the handshake
         * was KK, a frame from it decrypted, or the link outlived the window.
         */
        val accepted = CompletableDeferred<Unit>()

        /**
         * Whether the hub has said anything through the authenticated session.
         *
         * A close is only read as a refusal while nothing has come back. A
         * session that has carried a frame was plainly accepted, and its later
         * close is an ordinary disconnection -- a hub restarting, a phone losing
         * its network -- which must not be reported as a credential no hub will
         * ever take.
         */
        @Volatile
        var heardFromHub: Boolean = false

        /** The Noise pattern this connection's handshake completed with. */
        @Volatile
        var pattern: String? = null

        /** When this connection's handshake completed, for [closeRefuses]. */
        @Volatile
        var handshakeCompletedNs: Long? = null

        /**
         * How many calls began to wait inside the window and wait still: they
         * give the reading thread its turn once the window is over, and a
         * close read before they are done counts as one that came in time.
         */
        var deciding: Int = 0

        /** Ended by [disconnect], with nothing from the hub before it. */
        @Volatile
        var closedByCaller: Boolean = false

        val undecided: Boolean get() = !accepted.isCompleted && !ended.isCompleted

        fun sinceHandshakeMs(): Long = handshakeCompletedNs?.let { (System.nanoTime() - it) / 1_000_000 } ?: 0

        /** Waits until this link is accepted or ended, at most [timeoutMs]. */
        suspend fun awaitVerdict(timeoutMs: Long) {
            if (timeoutMs <= 0 || !undecided) return
            withTimeoutOrNull(timeoutMs) { select<Unit> { ended.onAwait {}; accepted.onAwait {} } }
        }
    }

    private var link = Link()

    /**
     * The KK attempt just made did not authenticate, so the next attempt of
     * this connect uses XX; see [connect].
     */
    private var xxRetry: Boolean = false

    public val authorization: String
        get() = Base64.getEncoder().encodeToString("$userAgent:${identity.accessKey}".toByteArray(Charsets.UTF_8))

    /**
     * The address this transport dials: the identity's WSS endpoint with the
     * access key added as its `authorization` query value. Treat it as a
     * secret.
     *
     * Throws [ThalovantConnectionException] when the identity has no usable
     * WSS endpoint, and [ThalovantCleartextRefusedException] when the endpoint
     * is plain `ws://` to a host that is not loopback while [allowCleartext]
     * is false.
     */
    public val endpoint: String
        get() {
            val given = identity.endpointFor(HubProtocol.WSS)
                ?: throw ThalovantConnectionException("The identity does not include a WSS endpoint.")
            // A URL scheme is case-insensitive, and endpointFor returns a
            // WS:// master as written; lower only the scheme.
            val raw = when {
                given.startsWith("wss://", ignoreCase = true) -> "wss://" + given.substring(6)
                given.startsWith("ws://", ignoreCase = true) -> "ws://" + given.substring(5)
                else -> throw ThalovantConnectionException("WSS endpoint must start with ws:// or wss://.")
            }
            // HttpUrl owns query encoding and fragment placement. Convert only
            // the scheme for parsing, then restore the public WebSocket URL.
            val url = ("http" + raw.substring(2)).toHttpUrlOrNull()
                ?: throw ThalovantConnectionException("Invalid WSS endpoint.")
            // Before the key joins the address: on ws:// it would cross the
            // network readable.
            if (!allowCleartext) cleartextHostToRefuse(raw, url)?.let { throw ThalovantCleartextRefusedException(it) }
            val builder = url.newBuilder().query(null)
            // Compare decoded names: %61uthorization is the same parameter.
            for (index in 0 until url.querySize) {
                val name = url.queryParameterName(index)
                if (name != "authorization") builder.addQueryParameter(name, url.queryParameterValue(index))
            }
            val authorized = builder.addQueryParameter("authorization", authorization).build().toString()
            return "ws" + authorized.substring(4)
        }

    /**
     * Connects and authenticates. A KK attempt that fails is followed at once,
     * inside the same connect and the same deadline, by one XX attempt.
     *
     * A KK handshake that does not authenticate -- the hub closing on its first
     * message, or its answer failing here -- means the password or the hub's
     * key is not what was pinned, and only XX can say which: a wrong password
     * is a refusal ([ThalovantIdentityException]), a changed hub key a
     * [ThalovantHubIdentityChangedException]. XX is not a downgrade: the pin is
     * still checked when it completes. The XX attempt's outcome is the connect's.
     */
    override suspend fun connect(timeoutMs: Long): Unit = connect(timeoutMs, givenUp = { false })

    /**
     * [connect] for a caller that may be closed while it waits its turn behind
     * another dial: once [givenUp] says so, no connection is made for it. A
     * connection made after the close would be one nobody owns. [beforeDial] is
     * called as each attempt begins, not for one that another call is making.
     */
    internal suspend fun connect(timeoutMs: Long, givenUp: () -> Boolean, beforeDial: suspend () -> Unit = {}) {
        require(timeoutMs > 0) { "timeoutMs must be positive." }
        val ready = withTimeoutOrNull(timeoutMs) {
            connectMutex.withLock {
                try {
                    connectOnce(givenUp, beforeDial)
                } catch (refused: ThalovantIdentityException) {
                    if (refused is ThalovantHubIdentityChangedException || !synchronized(sendLock) { xxRetry }) throw refused
                    connectOnce(givenUp, beforeDial)
                } finally {
                    synchronized(sendLock) { xxRetry = false }
                }
            }
            true
        }
        // withTimeoutOrNull catches only this call's timeout; an enclosing
        // coroutine deadline or cancellation remains a cancellation.
        if (ready == null) throw ThalovantConnectionException("HiveMind WSS handshake timed out.")
    }

    private suspend fun connectOnce(givenUp: () -> Boolean, beforeDial: suspend () -> Unit) {
        if (connected && handshakeComplete) {
            return
        }
        // Read before anything is changed: an endpoint this transport will
        // not dial -- none, an unreadable one, ws:// to another machine --
        // throws here and leaves the transport as it was, with no dial begun.
        val target = endpoint
        beforeDial()
        val (attempt, dialled) = synchronized(sendLock) {
            // Under the lock a close also takes: one before this is seen here,
            // and one after it ends the attempt by its generation.
            if (givenUp()) throw ThalovantConnectionException("The client was closed before this connection was made.")
            socket?.cancel()
            generation++
            resetSession()
            lastError = null
            phase = "connecting"
            connectStartedNs = System.nanoTime()
            connectDurationMs = null
            opened = CompletableDeferred()
            handshake = CompletableDeferred()
            // Nobody may be left waiting on a connection that is gone.
            link.ended.complete(ThalovantConnectionException("HiveMind WSS connection was replaced."))
            link = Link()
            generation to link
        }
        val request = Request.Builder()
            .url(target)
            .header("User-Agent", userAgent)
            .build()
        val dialler = clientFor(request.url)
        val webSocket = synchronized(sendLock) {
            check(attempt == generation) { "HiveMind connection was cancelled." }
            dialler.newWebSocket(request, SocketListener(attempt)).also { socket = it }
        }
        try {
            opened.await()
            handshake.await()
            // A completed handshake is not an accepted one. See
            // [acceptanceWindowMs]: the hub forms its opinion of this side's
            // static key after the last message it will ever receive from us,
            // says nothing when it is content, and closes when it is not. So
            // the connection is called ready only once it has survived the
            // window, and a close inside the window is raised here -- where a
            // caller is still listening -- rather than landing silently on a
            // connection that has already been reported good.
            if (acceptanceWindowMs > 0) {
                val began = System.nanoTime()
                val whole = acceptanceWindowMs >= REFUSAL_SETTLE_MS
                if (whole) decide(dialled)
                withTimeoutOrNull(acceptanceWindowMs - (System.nanoTime() - began) / 1_000_000) { dialled.ended.await() }
                // Read from the link, not from what the wait returned: when
                // this thread was held past the window, the timer and a close
                // that came in time are both due, and the timer can win.
                if (dialled.ended.isCompleted) throw dialled.ended.await()
                if (whole && !dialled.accepted.isCompleted) throw unconfirmed()
            }
        } catch (error: Throwable) {
            synchronized(sendLock) {
                dialled.ended.complete(
                    (error as? ThalovantException) ?: ThalovantConnectionException("HiveMind WSS connection was given up."),
                )
                if (attempt == generation) {
                    generation++
                    socket = null
                    resetSession()
                    phase = "error"
                    lastError = error
                }
            }
            webSocket.cancel()
            throw error
        }
    }

    /**
     * The client to dial [url] with: [client], with two differences that keep
     * the access key, which is in the address, where it was sent.
     *
     * - No redirect is followed, on any link: a hub never answers with one, and
     *   the next address could be a plain `http://` one.
     * - A plain link to this machine takes no proxy from the system. It is
     *   allowed because it never leaves the machine, but OkHttp asks
     *   `ProxySelector.getDefault()`, and a program's own selector or Android's
     *   Wi-Fi proxy can name a proxy for `localhost` too. A client the caller
     *   supplied inherits that selector without a word, and one it chose cannot
     *   be told from it, so the guard is for both. Only [OkHttpClient.proxy] is
     *   always set by hand: it is kept.
     *
     * Every other setting of the client is kept as well.
     */
    private fun clientFor(url: HttpUrl): OkHttpClient {
        val builder = client.newBuilder().followRedirects(false).followSslRedirects(false)
        if (!url.isHttps && client.proxy == null && isLoopbackHubHost(url.host)) {
            builder.proxy(Proxy.NO_PROXY)
            // Without an HTTP proxy, a plain Java socket still asks the system
            // for a SOCKS one. A socket factory of the caller's own is kept.
            if (client.socketFactory === SocketFactory.getDefault()) builder.socketFactory(DirectSockets)
        }
        return builder.build()
    }

    /**
     * Waits until [link], which is past its handshake, is accepted or ended. A
     * wait that runs out is never taken for acceptance: only a link still open
     * after the window is, and only once the thread that reads the socket has
     * had its turn.
     */
    private suspend fun decide(link: Link) {
        if (!link.undecided) return
        // Not on the caller's thread, which may be one its program holds.
        withContext(Dispatchers.IO) {
            val left = REFUSAL_SETTLE_MS - link.sinceHandshakeMs()
            // A call that comes after the window knows nothing of when a close
            // it meets was sent, so only one that waited through it counts.
            if (left > 0) synchronized(sendLock) { link.deciding++ }
            try {
                link.awaitVerdict(left)
                var turns = 0
                while (link.undecided && turns++ < READER_TURNS) {
                    // If the process itself was held -- a phone that froze the
                    // app -- the timer and a close waiting on the socket are
                    // due together. So accept only after a short wait that took
                    // no longer than it should: the reading thread ran too.
                    val began = System.nanoTime()
                    link.awaitVerdict(READER_TURN_MS)
                    if ((System.nanoTime() - began) / 1_000_000 <= READER_TURN_MS + READER_LATE_MS) {
                        synchronized(sendLock) {
                            if (link.undecided && link === this@HiveMindWssTransport.link && link.sinceHandshakeMs() >= REFUSAL_SETTLE_MS) {
                                link.accepted.complete(Unit)
                            }
                        }
                    }
                }
            } finally {
                if (left > 0) synchronized(sendLock) { link.deciding-- }
            }
        }
    }

    private fun unconfirmed() = ThalovantConnectionException("Whether the hub accepted this connection could not be confirmed.")

    /**
     * Returns once the hub is known to hold the session of [link], and throws
     * when it is known not to; see [sendHiveFrame].
     */
    private suspend fun settle(link: Link) {
        decide(link)
        if (link.accepted.isCompleted) return
        if (!link.ended.isCompleted) throw unconfirmed()
        val reason = link.ended.await()
        if (reason is ThalovantIdentityException) throw reason
        if (link.closedByCaller) return
        // Never the reason itself: a link can end on a send that wrote
        // nothing, which a question answers by going out again, and this
        // call's frame has been written.
        throw ThalovantConnectionException("The link ended before the hub had accepted it; what was sent may be lost.", reason)
    }

    /**
     * Waits for the hub's verdict on the current connection, for a health
     * check: throws a refusal, and says whether the hub is known to hold it.
     */
    internal suspend fun confirm(): Boolean {
        val current = synchronized(sendLock) { link }
        // Another call's redial, whose window has not begun.
        if (current.handshakeCompletedNs == null) return false
        try {
            settle(current)
        } catch (_: ThalovantConnectionException) {
            return false
        }
        return current.accepted.isCompleted && synchronized(sendLock) { current === link && !current.ended.isCompleted }
    }

    /** Whether the link is up and the hub is known to hold it. */
    internal val accepted: Boolean
        get() = synchronized(sendLock) { connected && handshakeComplete && link.accepted.isCompleted }

    override suspend fun disconnect(): Unit = hangUp(byCaller = true)

    /**
     * Closes the connection. Only a caller's own close ends a send waiting for
     * the hub's verdict quietly; a session dropping a link it gave up on
     * passes false, and the send fails.
     */
    internal fun hangUp(byCaller: Boolean) {
        synchronized(sendLock) {
            val current = socket
            socket = null
            generation++
            resetSession()
            phase = "closed"
            val error = ThalovantConnectionException("HiveMind WSS disconnected.")
            opened.completeExceptionally(error)
            handshake.completeExceptionally(error)
            if (!link.ended.isCompleted) {
                link.closedByCaller = byCaller // before the waiters wake and read it
                link.ended.complete(error)
            }
            // A refusal belongs to the session it ended: a send after this
            // finds a closed transport, not the earlier session's verdict.
            link = Link().also { it.ended.complete(error) }
            current?.close(1000, null)
        }
    }

    /**
     * Completes with the reason the connection current at the call ended,
     * once it has: a hub's close, a dropped socket, or [disconnect]. What a
     * session keeping the link waits on, so it notices a drop as it happens
     * rather than at its next probe.
     */
    internal fun linkEnded(): kotlinx.coroutines.Deferred<Throwable> = synchronized(sendLock) { link.ended }

    override fun addBusListener(listener: (ThalovantEvent) -> Unit): ThalovantSubscription {
        listeners.add(listener)
        return ThalovantSubscription { listeners.remove(listener) }
    }

    override suspend fun emitBus(eventType: String, data: JsonObject, context: JsonObject) {
        // A message that names no session of its own belongs to the kept one.
        val named = hubSessionId?.takeIf { sessionIdFromContext(context) == null }
            ?.let { contextWithCorrelation(context, sessionId = it, siteId = identity.siteId) } ?: context
        sendHiveFrame(
            hiveMessage(
                "bus",
                buildJsonObject {
                    put("type", eventType)
                    put("data", data)
                    put("context", named)
                },
            ),
        )
    }

    /**
     * Sends encrypted v3 JSON. Plaintext is reserved for the internal handshake.
     *
     * Returns when the frame is written, which is not yet proof that the hub
     * accepted the connection: this function cannot wait. After a [connect]
     * with the default window it has; otherwise use [sendHiveFrame].
     */
    public fun sendHiveMessage(message: JsonObject, encrypt: Boolean = true) { sendHiveMessageChecked(message, encrypt) {} }

    /** Writes one message and returns the link it went out on. */
    private fun sendHiveMessageChecked(message: JsonObject, encrypt: Boolean, checkCancellation: () -> Unit): Link {
        require(encrypt) { "Plaintext application messages are forbidden by HiveMind v3." }
        synchronized(sendLock) {
            checkCancellation()
            val session = noiseSession ?: throw notSent("Noise handshake is not complete.")
            val webSocket = socket ?: throw ThalovantNotSentException("HiveMind WSS transport is not connected.")
            for ((index, frame) in session.encrypt(message.toString().toByteArray()).withIndex()) {
                if (!webSocket.send(ByteString.of(*frame))) {
                    // A socket that took none of the message has not sent it.
                    val error = if (index == 0) ThalovantNotSentException("HiveMind WSS send failed.")
                        else ThalovantConnectionException("HiveMind WSS send failed.")
                    failHandshake(error)
                    throw error
                }
            }
            return link
        }
    }

    /** Why nothing could be written: the hub's refusal, when that is what ended this link. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun notSent(message: String): ThalovantException =
        link.ended.takeIf { it.isCompleted }?.getCompleted() as? ThalovantIdentityException ?: ThalovantNotSentException(message)

    /** A frame from the hub decrypted: it holds this session. */
    private fun heard() {
        link.heardFromHub = true
        link.accepted.complete(Unit)
    }

    private fun sendHandshake(noise: JsonObject) {
        val frame = hiveMessage("shake", buildJsonObject { put("noise", noise) })
        check(socket?.send(frame.toString()) == true) { "Noise handshake send failed." }
    }

    private fun handleRawMessage(raw: String, authenticated: Boolean = false): List<() -> Unit> {
        // Anything arriving through the authenticated session is the hub
        // speaking to a connection it kept, which settles the question a later
        // close would otherwise raise. See [SocketListener.closedAfterHandshake].
        if (authenticated) heard()
        val deliveries = mutableListOf<() -> Unit>()
        check(authenticated || noiseSession == null) { "Plaintext frame received after Noise negotiation." }
        val parsed = ThalovantJson.parseToJsonElement(raw).asObjectOrNull()
            ?: throw ThalovantConnectionException("Invalid HiveMind JSON frame.")
        val msgType = parsed.optionalString("msg_type") ?: error("Missing HiveMind message type.")
        val payload = parsed["payload"].asObjectOrNull() ?: EMPTY_JSON_OBJECT
        when (msgType) {
            "hello" -> if (!authenticated) {
                check(serverHello == null && noiseHandshake == null) { "Duplicate server HELLO." }
                check(!payload.optionalString("node_id").isNullOrBlank()) { "Server HELLO is missing node_id." }
                serverHello = payload
            }
            "handshake", "shake" -> {
                check(!authenticated) { "Unexpected encrypted handshake." }
                handleHandshake(payload)
            }
            "bus" -> {
                check(authenticated && handshakeComplete) { "Application frame received before Noise authentication." }
                val event = ThalovantEvent(
                    name = payload.optionalString("type") ?: return emptyList(),
                    data = payload["data"].asObjectOrNull() ?: EMPTY_JSON_OBJECT,
                    context = payload["context"].asObjectOrNull() ?: EMPTY_JSON_OBJECT,
                )
                for (listener in listeners.toList()) deliveries.add { listener(event) }
            }
            else -> check(authenticated) { "Unexpected plaintext application frame." }
        }
        if (authenticated && handshakeComplete) for (listener in hiveListeners.toList()) deliveries.add { listener(parsed) }
        return deliveries
    }

    private fun handleHandshake(payload: JsonObject) {
        val noise = payload["noise"].asObjectOrNull()
            ?: throw ThalovantConnectionException("HiveMind v3 Noise is required; legacy downgrade refused.")
        val hello = serverHello ?: error("Noise offer arrived before server HELLO.")
        val nodeId = hello.optionalString("node_id")!!
        val message = noise.optionalString("msg")
        if (message == null) {
            check(noiseHandshake == null) { "Duplicate Noise offer." }
            check((payload["max_protocol_version"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()?.let { it >= 3 } == true) {
                "Server does not advertise HiveMind v3."
            }
            fun offered(name: String): List<String> = (noise[name] as? JsonArray)?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content } ?: emptyList()
            val pin = noiseStore.pin(nodeId)
            val pattern = if (pin != null && !xxRetry && "KKpsk0" in offered("patterns")) "KKpsk0"
                else if ("XXpsk2" in offered("patterns")) "XXpsk2" else error("No supported Noise pattern offered.")
            val suite = Noise.suites.firstOrNull { it in offered("suites") } ?: error("No supported Noise suite offered.")
            val psk = cachedPsk?.takeIf { it.first == nodeId }?.second
                ?: Noise.derivePsk(identity.password, nodeId).also { cachedPsk = nodeId to it }
            // Only KK is sealed to the pinned key. XX learns the hub's key and
            // meets the pin once it has completed, below, so a hub that is not
            // the pinned one is told apart from a password that is wrong.
            val state = NoiseHandshake(pattern, suite, psk, Noise.prologue(hello, payload, "Noise_${pattern}_$suite"),
                noiseStore.staticKey(), pin.takeIf { pattern == "KKpsk0" })
            noiseHandshake = state
            val first = state.write("{\"binarize\":false,\"encodings\":[]}".toByteArray())
            sendHandshake(buildJsonObject { put("pattern", pattern); put("suite", suite); put("msg", Noise.hex(first)) })
        } else {
            val state = noiseHandshake ?: error("Noise message arrived before offer.")
            try {
                state.read(Noise.unhex(message))
            } catch (_: org.bouncycastle.crypto.InvalidCipherTextException) {
                // The hub's answer does not authenticate under the key this
                // password derives: the hub turned the credentials away (or
                // the negotiation was tampered with, which retrying will not
                // fix either). After KK it may equally be a hub whose key
                // changed, so the next attempt uses XX, which can tell.
                if (state.pattern == "KKpsk0") xxRetry = true
                throw ThalovantIdentityException(
                    "The hub did not accept this client's password. Pair this client with the hub again.",
                )
            }
            // The hub's key meets the pin before this side answers with its
            // own: XX learns that key in the hub's message, and a hub that is
            // not the pinned one gets nothing more from this client.
            noiseStore.verifyOrPin(nodeId, state.remoteStatic ?: error("Missing authenticated server static key."))
            if (!state.finished) sendHandshake(buildJsonObject { put("msg", Noise.hex(state.write())) })
            noiseSession = state.session()
            link.pattern = state.pattern
            noiseHandshake = null
            sendHiveMessage(helloMessage())
            handshakeComplete = true
            link.handshakeCompletedNs = System.nanoTime()
            // The hub could only answer KK with the key it pinned for this
            // client, so that answer is its acceptance. After XX this side has
            // merely written its last message.
            if (state.pattern == "KKpsk0") link.accepted.complete(Unit)
            phase = "ready"
            connectDurationMs = connectStartedNs?.let { (System.nanoTime() - it) / 1_000_000.0 }
            handshake.complete(Unit)
        }
    }

    private fun helloMessage(): JsonObject = hiveMessage(
        "hello",
        buildJsonObject {
            put("pubkey", identity.publicKey ?: "")
            put("session", buildJsonObject { put("session_id", hubSessionId ?: "thalovant-kotlin-${UUID.randomUUID()}") })
            put("site_id", identity.siteId)
        },
    )

    private fun failHandshake(error: Throwable) {
        lastError = error
        phase = "error"
        resetSession()
        socket?.cancel()
        opened.completeExceptionally(error)
        handshake.completeExceptionally(error)
        link.ended.complete(error)
    }

    private inner class SocketListener(private val currentGeneration: Long) : WebSocketListener() {
        private fun receive(action: () -> List<() -> Unit>) {
            val deliveries = synchronized(sendLock) {
                if (currentGeneration != generation) return@synchronized emptyList()
                try { action() } catch (error: Throwable) { failHandshake(error); emptyList() }
            }
            // Application callbacks cannot hold the cipher/send lock or turn
            // an authenticated session into a transport failure.
            for (deliver in deliveries) runCatching { deliver() }
        }
        override fun onOpen(webSocket: WebSocket, response: Response) = receive {
            socket = webSocket
            connected = true
            phase = "handshake"
            opened.complete(Unit)
            emptyList()
        }
        override fun onMessage(webSocket: WebSocket, text: String) = receive { handleRawMessage(text) }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = receive {
            val session = noiseSession ?: error("Binary frame received before Noise authentication.")
            val decryptedFrame = session.decrypt(bytes.toByteArray())
            // Anything that decrypts under the new session's keys is the hub
            // speaking to a connection it kept -- JSON or WIRE-1 binary, one
            // chunk of a larger message, its own encrypted HELLO -- so a later
            // close is its trouble, not a refusal. A decryption that fails
            // throws before this, and is no frame from the hub.
            heard()
            val frame = decryptedFrame ?: return@receive emptyList()
            check(frame.second) { "Binary HiveMind payloads were not negotiated." }
            val decrypted = frame.first
            // Text first, because that is what almost every frame is; a
            // WIRE-1 frame is not valid JSON and falls through to the codec.
            // Reading it as UTF-8 regardless is what silently lost a hub's
            // rendered speech: the bytes are a clip, not a document.
            val text = runCatching { decrypted.toString(Charsets.UTF_8) }.getOrNull()
            if (text != null && text.trimStart().startsWith("{")) {
                return@receive handleRawMessage(text, authenticated = true)
            }
            val decoded = runCatching { HiveWire.decode(decrypted) }.getOrNull()
                ?: return@receive handleRawMessage(text ?: "", authenticated = true)
            val binary = decoded.binary
            if (binary != null) {
                return@receive binaryListeners.toList().map { listener -> { listener(binary) } }
            }
            handleRawMessage(decoded.text ?: "", authenticated = true)
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = receive {
            // OkHttp/interceptor failures can contain the authorized request
            // URL. Never retain that message or cause in public diagnostics.
            val error = when (val status = response?.code) {
                // The upgrade itself refused: the hub, or the gateway in front
                // of it, read the access key and would not have it.
                401, 403 -> ThalovantIdentityException(
                    "The hub refused this client's credentials (HTTP $status). Pair this client with the hub again.",
                )
                else -> ThalovantConnectionException("HiveMind WSS connection failed.")
            }
            // The hub's own close, already read, stays the reason.
            if (!link.ended.isCompleted) failHandshake(error)
            emptyList()
        }

        /**
         * The hub's close frame, read here rather than in [onClosed], which
         * comes only after this side's answer has gone out: a send in between
         * would find a dead link with nothing to say why.
         */
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            receive {
                closedByHub(code)
                emptyList()
            }
            // A close frame without a status arrives as 1005, which no side may
            // send: OkHttp throws on it, and that used to turn the hub's
            // refusal into a failed connection. Answered with a normal closure.
            val answer = if (code in 1000..1003 || code in 1007..1014 || code in 3000..4999) code else 1000
            webSocket.close(answer, reason)
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = receive {
            closedByHub(code)
            emptyList()
        }

        private fun closedByHub(code: Int) {
            if (link.ended.isCompleted) return
            if (!handshakeComplete) {
                failHandshake(closedBeforeHandshake(code))
            } else {
                link.ended.complete(closedAfterHandshake(code))
                resetSession()
                phase = "closed"
            }
        }

        /**
         * What a close means once the handshake has already succeeded.
         *
         * Succeeding is not the same as being accepted. This side's static
         * key travels in the last handshake message, so the hub forms its
         * opinion of it after there is nothing left to answer: silence means
         * yes, a close means no.
         *
         * A connection that has since carried a frame was accepted, and its
         * close is an ordinary disconnection. Nothing came back and the socket
         * closed: the hub read this client's key and would not have it. That
         * asks the same thing of a person as a refused access key -- pair
         * again, which is the only thing that gives the hub a key it will
         * keep -- so it is reported as the same kind of failure.
         *
         * Only a close the way a hub refuses ([REFUSAL_CLOSE_CODES]) is read
         * so; an internal error or a restart right after the handshake is an
         * ordinary failure, as the reference reads it.
         */
        private fun closedAfterHandshake(code: Int): ThalovantException {
            // A close read while a call still waits for the verdict was on the
            // socket when the window ended; only its reading came late.
            val sinceMs = link.sinceHandshakeMs()
            val afterMs = if (link.deciding > 0 && !link.accepted.isCompleted) minOf(sinceMs, REFUSAL_SETTLE_MS) else sinceMs
            // OkHttp hands the code over with the close itself, so it is never late here.
            val refused = closeRefuses(code, closedAfterHandshakeMs = afterMs, codeLateMs = 0, afterAuthenticatedFrame = link.heardFromHub)
            return when {
                !refused -> ThalovantConnectionException("HiveMind WSS closed ($code).")
                // hivemind-core pins the first static key a connection presents
                // and aborts as soon as an XX handshake shows it another. After
                // KK the hub could only have completed with the key it pinned,
                // so the same close there is a plain refusal.
                link.pattern == "XXpsk2" -> ThalovantClientKeyRejectedException(
                    keyFolder = noiseStore.directory.toString(),
                    otherKeyFolder = noiseStore.otherFolder?.toString(),
                )
                else -> ThalovantIdentityException(
                    "The hub closed this connection without accepting it. Pair this client with the hub again.",
                )
            }
        }

        /**
         * The close code says whose problem this is, so it decides the type.
         *
         * A hub that refuses an access key closes during the handshake --
         * with no status for a key it does not know and after a Noise abort,
         * with 1008 for a malformed authorization, with 1000 from hubs that
         * close politely -- at any step of it, between its HELLO and its offer
         * included. Reporting that as a connection failure sends somebody to
         * check their network for a credential the hub has already read and
         * rejected -- the one thing their network cannot fix. The identity type
         * already exists and already means "the hub would not accept this
         * client", so a refusal raises that instead.
         *
         * A close during a KK attempt is also what a hub does when it cannot
         * read a KK first message, because the password changed or its own
         * key did; the next attempt uses XX, which can tell.
         *
         * The server's own `reason` is never echoed: it is remote text, and the
         * code carries everything a caller should branch on.
         */
        private fun closedBeforeHandshake(code: Int): ThalovantException {
            if (!closeRefuses(code)) {
                return ThalovantConnectionException("HiveMind WSS closed before Noise handshake completed ($code).")
            }
            if (noiseHandshake?.pattern == "KKpsk0") xxRetry = true
            return ThalovantIdentityException(
                "The hub refused this client's credentials. Pair this client with the hub again.",
            )
        }
    }

    private companion object {
        /** How long [decide] waits after the window for the reading thread to report a close. */
        const val READER_TURN_MS: Long = 20

        /** How much longer than that it may take before the process counts as having been held. */
        const val READER_LATE_MS: Long = 50

        /** How often [decide] tries before it says it could not tell. */
        const val READER_TURNS: Int = 50

        val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * The host to refuse when [endpoint], a `ws://` or `wss://` address that
 * OkHttp read as [url], would send the access key readable over a network;
 * null when it may be dialled.
 *
 * The host dialled decides, so `ws://127.0.0.1@hub.example` is `hub.example`.
 * But OkHttp also rewrites some hosts to `127.0.0.1` or `localhost`, such as
 * the IPv4-mapped `[::ffff:127.0.0.1]`. Every SDK reads the host as written,
 * so those are refused, under the name they were written with.
 */
internal fun cleartextHostToRefuse(endpoint: String, url: HttpUrl): String? {
    if (url.isHttps || url.host == "::1") return null
    val written = writtenHost(endpoint)
    val dialsLoopback = isLoopbackHubHost(url.host)
    if (dialsLoopback && written == url.host) return null
    val rewritten = dialsLoopback || (':' in written && ':' !in url.host)
    return if (rewritten) written else url.host
}

/** The host of [endpoint] as it was written, in lower case: no user, port or brackets. */
private fun writtenHost(endpoint: String): String {
    val authority = endpoint.trim().substringAfter("://").trimStart('/', '\\')
        .takeWhile { it !in "/\\?#" }.substringAfterLast('@')
    val host = if (authority.startsWith("[")) authority.substring(1).substringBefore(']') else authority.substringBefore(':')
    return host.lowercase()
}

/**
 * Whether [host] never leaves this machine: `localhost`, an IPv4 address in
 * `127.0.0.0/8` written as four plain decimal numbers, or `::1`.
 *
 * [host] is a host as OkHttp's `HttpUrl` gives it: lower case, an IPv6
 * address in its shortest form and without brackets. Nothing is looked up. A
 * name that only resolves to loopback, a short or hexadecimal spelling such
 * as `127.1` or `0x7f.0.0.1`, and an octet with a leading zero are all "not
 * loopback": refusing a link that was safe costs a setting, and dialling one
 * that was not costs the access key.
 */
internal fun isLoopbackHubHost(host: String): Boolean {
    if (host == "localhost" || host == "::1") return true
    val octets = host.split('.')
    if (octets.size != 4 || octets[0] != "127") return false
    return octets.all { octet ->
        octet.length in 1..3 && octet.all { it in '0'..'9' } && (octet.length == 1 || octet[0] != '0') && octet.toInt() <= 255
    }
}

/**
 * The close codes (RFC 6455) a hub turns credentials away with: no status at
 * all (1005) for an access key it does not know and after a Noise abort, 1008
 * for a malformed authorization, and 1000 from hubs that close politely --
 * hivemind-core's abort path calls `disconnect()`, whose default it is. Any
 * other code -- 1001 going away, 1011 an internal error, 1013 try again later,
 * a socket that ended with no close frame (1006) -- is the hub's trouble or
 * the network's, not a verdict on the credentials, and telling somebody to
 * pair again over it would throw away a good one.
 */
internal val REFUSAL_CLOSE_CODES: Set<Int> = setOf(1000, 1005, 1008)

/** How long after the handshake a close is still the hub's answer to it; [DEFAULT_ACCEPTANCE_WINDOW_MS]. */
internal const val REFUSAL_SETTLE_MS: Long = DEFAULT_ACCEPTANCE_WINDOW_MS

/**
 * How late a transport may learn a close's code and still have it count. Some
 * (URLSession) report that a socket closed before they report how; OkHttp
 * hands the code over with the close.
 */
internal const val CLOSE_CODE_GRACE_MS: Long = 250

/**
 * Whether a close is the hub refusing the credentials rather than a drop.
 *
 * [code] is the RFC 6455 close code, null when the socket ended without one.
 * [closedAfterHandshakeMs] is when the close happened, counted from the end of
 * the handshake, or null for a close during it: the close's own time decides,
 * not when the transport reported it. [codeLateMs] is how long after the close
 * the transport learnt the code. [afterAuthenticatedFrame] says whether the hub
 * had sent anything that decrypted under the new session's keys: a hub refuses
 * a key before it writes a single transport frame, so a close after one is the
 * hub's trouble. `link-keeping-vectors.json` holds every SDK to this rule.
 */
internal fun closeRefuses(
    code: Int?,
    closedAfterHandshakeMs: Long? = null,
    codeLateMs: Long = 0,
    afterAuthenticatedFrame: Boolean = false,
): Boolean {
    if (afterAuthenticatedFrame) return false
    if (code == null || code !in REFUSAL_CLOSE_CODES || codeLateMs > CLOSE_CODE_GRACE_MS) return false
    return closedAfterHandshakeMs == null || closedAfterHandshakeMs <= REFUSAL_SETTLE_MS
}

internal fun hiveMessage(msgType: String, payload: JsonObject, metadata: JsonObject = EMPTY_JSON_OBJECT): JsonObject =
    buildJsonObject {
        put("msg_type", msgType)
        put("payload", payload)
        put("metadata", metadata)
        put("route", JsonArray(emptyList()))
        put("node", JsonNull)
        put("target_site_id", JsonNull)
        put("target_pubkey", JsonNull)
        put("source_peer", JsonNull)
    }

/** Sockets that ask no proxy selector: each goes straight to its address. */
private object DirectSockets : SocketFactory() {
    override fun createSocket(): Socket = Socket(Proxy.NO_PROXY)

    override fun createSocket(host: String, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        createSocket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}

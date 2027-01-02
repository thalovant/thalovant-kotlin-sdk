package com.thalovant.sdk

import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * How a [HubSession] waits, in seconds: the retry ladder and the probe cadence.
 *
 * The numbers are the appliance's. A hub link drops a few times a day and its
 * refusals clear in about a minute, so the ladder starts at ten seconds and
 * stops at two minutes; the probe comes round every minute while a link is
 * held and every five seconds while none is.
 *
 * [refusalGraceSeconds] is how long [HubSession.run] keeps trying through
 * refusals before it gives up: a connection just created is refused until its
 * hub has admitted it, about ninety seconds, so a refusal is only final once
 * it has lasted this long.
 */
public data class HubSessionPolicy(public val retrySeconds: Double = 10.0,
    public val retryCeilingSeconds: Double = 120.0, public val probeSeconds: Double = 60.0,
    public val probeDownSeconds: Double = 5.0, public val refusalGraceSeconds: Double = 600.0) {
    init { require(listOf(retrySeconds,retryCeilingSeconds,probeSeconds,probeDownSeconds,refusalGraceSeconds).all { it.isFinite() && it > 0 } && retryCeilingSeconds >= retrySeconds) }
    public fun nextWait(current: Double): Double = minOf(current*2,retryCeilingSeconds)
}
/** What happened to one attempt at keeping a link up; see [LinkSupervisor]. */
public enum class LinkOutcome(public val wireName: String) {
    /** The link came up. */
    UP("up"),

    /** An established link went down. */
    DROPPED("dropped"),

    /** The hub or the network could not be reached. */
    FAILED("failed"),

    /** The hub turned the credentials away ([ThalovantIdentityException]). */
    REFUSED("refused"),

    /** The hub's Noise key is not the pinned one ([ThalovantHubIdentityChangedException]). */
    KEY_CHANGED("key_changed"),
}

/** What a [LinkSupervisor] says to do next. */
public enum class LinkAction(public val wireName: String) {
    /** The link is up: keep it, and probe it. */
    HOLD("hold"),

    /** Dial again after [LinkDecision.waitSeconds]. */
    RETRY("retry"),

    /** Stop: retrying cannot help. [LinkDecision.reason] says why. */
    GIVE_UP("give_up"),
}

/** One decision of a [LinkSupervisor]: [action], after [waitSeconds], for [reason] when giving up. */
public data class LinkDecision(
    public val action: LinkAction,
    public val waitSeconds: Double = 0.0,
    public val reason: LinkOutcome? = null,
) {
    /**
     * Whether this gives up because the hub rejected this client's own key
     * ([ThalovantClientKeyRejectedException]). [reason] is then
     * [LinkOutcome.REFUSED]: the rejection is a refusal of its own kind,
     * carried beside the outcome rather than as a new [LinkOutcome] entry, so
     * a `when` written over [LinkOutcome] keeps compiling.
     */
    public var clientKeyRejected: Boolean = false
        internal set

    /** [reason] as the shared vectors name it: `refused`, `key_changed`, or `client_key_rejected`. */
    public val reasonName: String? get() = if (clientKeyRejected) "client_key_rejected" else reason?.wireName
}

/**
 * How a long-lived link is kept up, as a pure function of what happened and when.
 *
 * [HubSession.run] asks it after every attempt, and a host that drives
 * [HubSession.connect] on its own schedule can ask it too. Every SDK keeps the
 * same rules (`link-keeping-vectors.json`):
 *
 * - [LinkOutcome.UP]: hold, and start the ladder and the refusal clock afresh;
 * - [LinkOutcome.DROPPED]: dial again at once;
 * - [LinkOutcome.FAILED]: wait the ladder's step -- [HubSessionPolicy.retrySeconds],
 *   doubling to [HubSessionPolicy.retryCeilingSeconds] -- and stop counting refusals;
 * - [LinkOutcome.REFUSED]: a new connection is refused until its hub admits
 *   it, so wait the ladder's step as for a failure, until refusals have lasted
 *   [HubSessionPolicy.refusalGraceSeconds] since the first of them; then give up;
 * - [LinkOutcome.KEY_CHANGED]: give up at once; retrying cannot change a key;
 * - a refusal that is the hub rejecting this client's own key: give up at once
 *   (`after(REFUSED, now, clientKeyRejected = true)`).
 *
 * Not thread-safe: one supervisor follows one link.
 */
public class LinkSupervisor(public val policy: HubSessionPolicy = HubSessionPolicy()) {
    private var wait = policy.retrySeconds
    private var refusedSince: Double? = null

    /**
     * The decision after [outcome], observed at [nowSeconds]; [clientKeyRejected]
     * says a [LinkOutcome.REFUSED] was the hub rejecting this client's own key
     * ([ThalovantClientKeyRejectedException]), which gives up at once: no
     * handshake recovers from it.
     */
    public fun after(outcome: LinkOutcome, nowSeconds: Double, clientKeyRejected: Boolean): LinkDecision {
        if (clientKeyRejected && outcome == LinkOutcome.REFUSED) {
            return LinkDecision(LinkAction.GIVE_UP, reason = LinkOutcome.REFUSED).also { it.clientKeyRejected = true }
        }
        return after(outcome, nowSeconds)
    }

    /** The decision after [outcome], observed at [nowSeconds] on any monotonic clock. */
    public fun after(outcome: LinkOutcome, nowSeconds: Double): LinkDecision {
        when (outcome) {
            LinkOutcome.UP -> {
                wait = policy.retrySeconds
                refusedSince = null
                return LinkDecision(LinkAction.HOLD)
            }
            LinkOutcome.DROPPED -> return LinkDecision(LinkAction.RETRY, 0.0)
            LinkOutcome.KEY_CHANGED -> return LinkDecision(LinkAction.GIVE_UP, reason = LinkOutcome.KEY_CHANGED)
            LinkOutcome.REFUSED -> {
                val since = refusedSince ?: nowSeconds.also { refusedSince = it }
                if (nowSeconds - since >= policy.refusalGraceSeconds) {
                    return LinkDecision(LinkAction.GIVE_UP, reason = LinkOutcome.REFUSED)
                }
            }
            LinkOutcome.FAILED -> refusedSince = null
        }
        val step = wait
        wait = policy.nextWait(wait)
        return LinkDecision(LinkAction.RETRY, step)
    }

    /**
     * The computer slept or changed network: the ladder counted failures of
     * another one, and starts at its first step again. The refusal clock goes
     * on, for a refusal is the hub's own word.
     */
    public fun moved() {
        wait = policy.retrySeconds
    }
}

public fun alive(client: ThalovantClient?): Boolean = client != null && client.transport.connected && client.transport.handshakeComplete
/**
 * Owns one hub connection, kept by policy rather than by luck.
 *
 * Either call [probe] at [probeDelay] intervals from the host, or let [run]
 * keep the link: it reconnects on the [HubSessionPolicy] ladder, notices a
 * dropped link as it drops, and treats refusals as "not admitted yet" for
 * [HubSessionPolicy.refusalGraceSeconds]. It also replaces the link as soon as
 * the computer or phone has slept or changed network. [connected] says whether the link is
 * up, as a [StateFlow]. Subscriptions made with [on] follow every client the
 * session builds.
 *
 * A refusal ([ThalovantRuntimeException]) and a request the hub handled with
 * nothing to say ([ThalovantNoReplyException]) are the hub answering, and the
 * link is kept; any other failure of a call drops it.
 *
 * A failed admitted call is never replayed; Ask may trigger an action. Calls
 * take turns, except [reply]: an answer to something the hub asked goes out
 * on the live link at once, even while an [ask] is waiting for its own reply.
 */
public class HubSession(connect: suspend () -> ThalovantClient,
    public val policy: HubSessionPolicy = HubSessionPolicy(),
    private val clock: () -> Double = { System.nanoTime()/1_000_000_000.0 },
    warm: Boolean = true) {
    /** Builds and connects a client; `connect` itself is the one-attempt call below. */
    private val build: suspend () -> ThalovantClient = connect
    private val lock = Any()
    private val busy = Mutex()
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    /** For the closes of old links. Not [scope]: a [close] that failed ends that one, and can be called again. */
    private val closings = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var client: ThalovantClient? = null
    private var retired: ThalovantClient? = null
    private var retiring: Deferred<Unit>? = null
    private var closed = false
    /** The session has held a client since a question last waited a whole window for one in vain. */
    private val linkProof = LinkProof()
    private var warming: Job? = null
    private class Listener(val name: String,val handler: (ThalovantEvent)->Unit,var bound: ThalovantSubscription? = null)
    private val listeners = linkedSetOf<Listener>()
    private val closing = CompletableDeferred<Unit>()
    private val linkUp = MutableStateFlow(false)
    /** The last dial, whichever call made it, ended in this SDK's refusal of a `ws://` address; [run] does not wait then. */
    private val cleartextRefused = MutableStateFlow(false)
    internal val supervisor = LinkSupervisor(policy)
    /** The looks of each [run] under way. */
    private val moving = CopyOnWriteArrayList<Moves>()
    private val beforeDial: suspend () -> Unit = { for (moves in moving) moves.dialling() }

    /**
     * Whether a client is held and its link came up, as it changes: `true`
     * once a connection is made, `false` once one is dropped or the session
     * closes. What an app shows as "connected".
     */
    public val connected: StateFlow<Boolean> = linkUp.asStateFlow()
    @Volatile public var retryAt: Double = 0.0; private set
    @Volatile public var retryWait: Double = policy.retrySeconds; private set
    public val held: Boolean get() = synchronized(lock) { client != null }
    init { if (warm) warm() }
    public fun probeDelay(): Double = if (held) policy.probeSeconds else policy.probeDownSeconds
    public fun on(eventName: String,handler: (ThalovantEvent)->Unit): ThalovantSubscription = synchronized(lock) {
        check(!closed) { "Hub session is closed" }
        val listener=Listener(eventName,handler,client?.on(eventName,handler=handler));listeners.add(listener)
        ThalovantSubscription { synchronized(lock) { listener.bound?.close(); listeners.remove(listener) }; Unit }
    }
    // Failed disconnects can retain a live transport: retry cleanup before replacement.
    // Only the session's own close() is the caller hanging up; any other drop
    // fails a reply still waiting for the hub's verdict on that link.
    // The close runs on a scope of its own: a caller that gives up on a slow
    // one leaves it running, and the next call waits for it before dialling.
    private suspend fun cleanup(byCaller: Boolean = false) {
        val ending = synchronized(lock) {
            val old = retired ?: return
            retiring ?: closings.async {
                try {
                    if (byCaller) old.close() else old.drop()
                    synchronized(lock) { retired = null }
                } finally { synchronized(lock) { retiring = null } }
            }.also { retiring = it }
        }
        try {
            ending.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Hub session is closed", cancelled) // close() cut it short, not this caller
        }
    }
    /** The close of an old link still under way gets [leftCloseMs] once the session closes, then is cancelled itself. */
    private suspend fun endLeftClose() {
        val left = synchronized(lock) { retiring }?.takeUnless { it.isCancelled } ?: return
        if (withTimeoutOrNull(leftCloseMs) { left.join(); true } != null) return
        synchronized(lock) { if (retiring === left) retired = null }
        left.cancel()
        withTimeoutOrNull(LEFT_CANCEL_MS) { left.join() }
    }
    internal var leftCloseMs: Long = 5_000
    private suspend fun drop(byCaller: Boolean = false) {
        synchronized(lock) {
            if (client != null) { retired=client; client=null }
            for (listener in listeners) { listener.bound?.close(); listener.bound=null }
        }
        linkUp.value = false
        cleanup(byCaller)
    }
    private suspend fun ensure(question: QuestionRecovery? = null): ThalovantClient {
        synchronized(lock) { check(!closed) { "Hub session is closed" }; client?.let { return it } }
        cleanup()
        beforeDial()
        var fresh: ThalovantClient? = null
        try {
            fresh=build()
            fresh.beforeDial=beforeDial // a question can make this client dial again by itself
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                check(!closed) { "Hub session is closed" }
                for (listener in listeners) listener.bound=fresh.on(listener.name,handler=listener.handler)
                client=fresh;retryAt=0.0;retryWait=policy.retrySeconds;linkProof.cameUp()
            }
            linkUp.value = true
            cleartextRefused.value = false
            // A link made here is up, whichever call made it: connect(),
            // reply(), an ask or an emit, or warm(). Recording it only in
            // connect() left a refusal run() had seen still counting after an
            // ask had brought the link up, so a refusal after a later drop was
            // judged against the old one's grace and gave up at once.
            synchronized(supervisor) { supervisor.after(LinkOutcome.UP, clock()) }
            return fresh
        } catch (error: Exception) {
            synchronized(lock) { retryAt=clock()+retryWait;retryWait=policy.nextWait(retryWait);retired=fresh }
            if (error !is CancellationException) cleartextRefused.value = error is ThalovantCleartextRefusedException
            cleanupAfterFailure(error, question)
            throw error
        }
    }
    /** Drops the client, waiting for its close no longer than [question] has. */
    private suspend fun cleanupAfterFailure(original: Exception, question: QuestionRecovery? = null) {
        try {
            withContext(NonCancellable) {
                if (question?.bounded == true) {
                    val dropping = scope.async(start = CoroutineStart.UNDISPATCHED) { drop() }
                    withTimeoutOrNull(question.sendLeftMs()) { dropping.await() }
                } else drop()
            }
        }
        catch (cleanup: Exception) { if (cleanup !== original) original.addSuppressed(cleanup) }
    }
    public fun warm(): Job? = synchronized(lock) {
        if (closed || clock()<retryAt) return@synchronized null
        if (warming?.isActive == true) return@synchronized warming
        scope.launch { try { busy.withLock { ensure() } } catch(error: CancellationException) { throw error } catch (_: Exception) { /* Backoff records the failure. */ } }.also { warming=it }
    }
    public suspend fun probe() {
        if (!busy.tryLock()) return
        try {
            val current=synchronized(lock) { if(closed)return;client }
            if(current != null && !alive(current)) drop()
        } finally { busy.unlock() }
        if(!held)warm()
    }
    /**
     * [ensure] for an ask: when the session has had a link and cannot dial one
     * now, keep trying for the question's window. The retry ladder counts the
     * whole wait as the one failure it began with. Every attempt, the first
     * included, ends with the question's timeout, and so does closing a dead
     * link before it.
     */
    private suspend fun ensureForQuestion(question: QuestionRecovery): ThalovantClient {
        val proven = linkProof.holds
        try {
            if (!question.bounded) return ensureAlive()
            return withTimeoutOrNull(question.leftMs()) { ensureAlive(question) } ?: throw questionNotSentInTime()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (!proven || !questionWorthWaitingFor(error)) throw error
            val (at, step) = synchronized(lock) { retryAt to retryWait }
            var made: ThalovantClient? = null
            try {
                val window = question.open()
                window.until(error, { synchronized(lock) { closed } }, { linkProof.spent(window) }) { made = ensure(question) }
            } catch (failed: Exception) {
                synchronized(lock) { retryAt = at; retryWait = step }
                throw failed
            }
            return made!!
        }
    }
    /** [ensure], once a client whose link is gone has been let go. */
    private suspend fun ensureAlive(question: QuestionRecovery? = null): ThalovantClient {
        val current=synchronized(lock) { client }
        if(current != null && !alive(current))drop()
        return ensure(question)
    }
    /** Takes this session's turn; a question gives up its place when its timeout passes. */
    private suspend fun <T> call(question: QuestionRecovery? = null, block: suspend (ThalovantClient)->T): T =
        if (question?.bounded == true) busy.withLockWithin(question.leftMs(), ::questionNotSentInTime) { callNow(question, block) }
        else busy.withLock { callNow(question, block) }
    private suspend fun <T> callNow(question: QuestionRecovery?, block: suspend (ThalovantClient)->T): T {
        val connected=if(question == null) ensureAlive() else ensureForQuestion(question)
        try { return block(connected) }
        // A refusal, or a request handled with nothing to say: either one is
        // the hub answering, so the link stays.
        catch(error: ThalovantRuntimeException) { throw error }
        catch(error: ThalovantNoReplyException) { throw error }
        catch(error: Exception) {
            // Nothing was sent and the link is up: it stays, for the calls beside and after this one.
            if (question?.heldBack == true && alive(connected)) throw error
            // The client waited a whole window in vain; the session does not wait another.
            question?.wait?.let { if (it.ranOut) linkProof.spent(it) }
            cleanupAfterFailure(error, question);throw error
        }
    }
    public suspend fun ask(text: String,timeoutMs: Long=Long.MIN_VALUE,lang: String="en-us",sessionId: String?=null,
        requestId: String?=null,context: JsonObject=EMPTY_JSON_OBJECT,replySettleMs: Long?=null,emptyReplyWaitMs: Long?=null): ThalovantReply {
        val implicit = timeoutMs == Long.MIN_VALUE
        val budget = if (implicit) 12000L else timeoutMs
        val deadline = System.nanoTime() + budget * 1_000_000
        val question = QuestionRecovery(deadline, bounded = budget > 0)
        return call(question) {
            // Time spent getting the link back is the question's own time.
            val left = if (budget <= 0) budget else minOf((deadline - System.nanoTime()) / 1_000_000, budget)
            if (budget > 0 && left <= 0) {
                question.heldBack = true
                throw questionNotSentInTime()
            }
            it.askWithin(text,left,lang,sessionId,requestId,context,replySettleMs,emptyReplyWaitMs,implicit,question)
        }
    }
    public suspend fun emit(eventType: String,data: JsonObject=EMPTY_JSON_OBJECT,context: JsonObject=EMPTY_JSON_OBJECT): Unit = call { it.emit(eventType,data,context) }

    /**
     * Answers a message the hub sent, back along the route it came
     * ([ThalovantClient.reply]).
     *
     * Never waits behind a running [ask]. An ask holds the session for as long
     * as it waits for its answer -- seconds -- and a hub that asked this client
     * something waits for its reply with a deadline of its own: a Home
     * Assistant request is timed out after ten seconds. So a reply goes out on
     * the live link at once. Only when no link is up does it connect first,
     * taking its turn like any other call.
     *
     * Withdrawing a reply -- cancelling it while it still waits, as the home
     * link does when the hub's bound passes -- is not a failure of the link:
     * it is not sent, and the connection is left exactly as it was. A
     * connection this reply had to make is the session's, made on the
     * session's own scope, and stays up whether the reply is withdrawn or not.
     */
    public suspend fun reply(event: ThalovantEvent,msgType: String,data: JsonObject=EMPTY_JSON_OBJECT,context: JsonObject=EMPTY_JSON_OBJECT) {
        val live = synchronized(lock) { check(!closed) { "Hub session is closed" }; client }
        val (target, up) = if (live != null && alive(live)) live to true else scope.async {
            busy.withLock {
                val current = synchronized(lock) { client }
                if (current != null && !alive(current)) drop()
                ensure().let { it to alive(it) }
            }
        }.await()
        // A client dropped meanwhile is not the session's any more, and must not dial again.
        target.reply(event, msgType, data, context, dials = !up)
        // A reply that went out is a link that is up, as a connect is; one on
        // a link left meanwhile says nothing of the next.
        synchronized(lock) {
            if (client === target) synchronized(supervisor) { supervisor.after(LinkOutcome.UP, clock()) }
        }
    }

    /**
     * Makes one attempt now: returns with a live link, or throws why there is none.
     *
     * [ThalovantIdentityException] when the hub turned the credentials away --
     * a connection it has not admitted yet, or one that was deleted --
     * [ThalovantCleartextRefusedException] for a `ws://` address this SDK does
     * not dial, and
     * [ThalovantConnectionException] or [ThalovantTimeoutException] for
     * everything else. A link already up is kept; this does not dial again.
     * Not held back by the retry ladder: a host that asks gets an attempt.
     */
    public suspend fun connect() {
        busy.withLock {
            val current = synchronized(lock) { check(!closed) { "Hub session is closed" }; client }
            if (current != null) {
                if (alive(current)) return
                log.fine { "hub link: dropped" }
                drop()
            }
            log.fine { "hub link: connecting" }
            ensure() // records the link as up with the supervisor
            log.fine { "hub link: up" }
        }
    }

    /**
     * Stays connected until [close], by policy; returns once the session is closed.
     *
     * A link [connect] already opened is the one kept; it is not dialled
     * again. While a link is held this watches it, notices a drop as it
     * happens rather than at the next probe, and dials again at once. After a
     * failed attempt it waits [HubSessionPolicy.retrySeconds], doubling up to
     * [HubSessionPolicy.retryCeilingSeconds]. [LinkSupervisor] holds these
     * rules, and every SDK keeps them.
     *
     * When the computer or phone has slept or changed network, a held link is
     * replaced without waiting for its ping to go unanswered, once no [ask] or
     * [emit] is under way; with no link, this dials at once and starts the
     * ladder afresh. It looks every two seconds, and only while it runs: a
     * suspended app notices when it runs again.
     *
     * A hub refusing the credentials ([ThalovantIdentityException]) is retried
     * like any other failure until the refusals have lasted
     * [HubSessionPolicy.refusalGraceSeconds] -- a connection just created is
     * refused until its hub admits it -- and then that refusal is thrown. A
     * hub whose key no longer matches the pinned one
     * ([ThalovantHubIdentityChangedException]) is thrown at once: waiting does
     * not change a key. Neither does a hub that rejected this client's own key
     * ([ThalovantClientKeyRejectedException]): thrown at once too. So is a
     * `ws://` address this SDK does not dial
     * ([ThalovantCleartextRefusedException]), also when another call or [warm]
     * meets it while this waits for its next attempt. Anything
     * that is not a connection failure is thrown as it happens.
     *
     * Every attempt, drop and recovery is logged at `FINE` on the
     * `com.thalovant.sdk.session` logger and nowhere louder; what deserves more
     * is for the application to say.
     */
    public suspend fun run(): Unit = runWatching(Moves())

    internal suspend fun runWatching(moves: Moves): Unit = coroutineScope {
        moves.look()
        moving += moves
        // Beside everything else, so that a sleep during a dial is seen too.
        val looking = launch { moves.keepLooking() }
        try {
            keepUp(moves)
        } finally {
            looking.cancel()
            moving -= moves
        }
    }

    private suspend fun keepUp(moves: Moves) {
        while (!isClosed()) {
            moves.look()
            val seen = moves.seen.value
            val current = synchronized(lock) { client }
            if (current != null && alive(current)) {
                if (moves.leftBehind) {
                    leave(current, moves)
                    continue
                }
                awaitAny(policy.probeSeconds, { awaitDrop(current) }, { moves.seen.first { it != seen } })
                if (isClosed()) return
                if (!alive(current)) {
                    log.fine { "hub link: dropped" }
                    // A question can have brought it up again meanwhile.
                    try {
                        busy.withLock { if (synchronized(lock) { client } === current && !alive(current)) drop() }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (isClosed()) return // close() cut the old link's close short
                        throw failure
                    }
                    decide(LinkOutcome.DROPPED)
                }
                continue
            }
            val decision = try {
                connect()
                continue
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: ThalovantClientKeyRejectedException) {
                if (isClosed()) return
                log.fine { "hub link: the hub rejected this client's key (${rejected.message})" }
                synchronized(supervisor) { supervisor.after(LinkOutcome.REFUSED, clock(), clientKeyRejected = true) }
                throw rejected
            } catch (changed: ThalovantHubIdentityChangedException) {
                if (isClosed()) return
                log.fine { "hub link: the hub's key changed (${changed.message})" }
                decide(LinkOutcome.KEY_CHANGED)
                throw changed
            } catch (refused: ThalovantCleartextRefusedException) {
                // Not the hub's word, so not the supervisor's to judge:
                // nothing was dialled, and only the caller can change it.
                if (isClosed()) return
                log.fine { "hub link: not dialled (${refused.message})" }
                throw refused
            } catch (refusal: ThalovantIdentityException) {
                if (isClosed()) return
                log.fine { "hub link: refused (${refusal.message})" }
                beforeFailedAttemptDecision?.invoke()
                (decideFailed(LinkOutcome.REFUSED) ?: continue).also { if (it.action == LinkAction.GIVE_UP) throw refusal }
            } catch (failure: Exception) {
                if (isClosed()) return
                if (failure !is ThalovantConnectionException && failure !is ThalovantTimeoutException &&
                    failure !is java.io.IOException) throw failure
                log.fine { "hub link: attempt failed (${failure.message})" }
                beforeFailedAttemptDecision?.invoke()
                decideFailed(LinkOutcome.FAILED) ?: continue
            }
            moves.look()
            val before = moves.seen.value
            // It moved during the attempt, which says nothing of here.
            if (moves.leftBehind) {
                startAfresh()
                continue
            }
            log.fine { "hub link: next attempt in ${decision.waitSeconds}s" }
            // A link another call brings up meanwhile is one to watch, and a
            // refused address one it met is for the next attempt to throw now.
            awaitAny(
                decision.waitSeconds, { connected.first { it } }, { moves.seen.first { it != before } },
                { cleartextRefused.first { it } },
            )
            moves.look()
            if (moves.seen.value != before) startAfresh()
        }
    }

    /** The ladders of [run] and of [warm], after a move. */
    private fun startAfresh() {
        synchronized(supervisor) { supervisor.moved() }
        synchronized(lock) { retryAt = 0.0; retryWait = policy.retrySeconds }
    }

    private fun decide(outcome: LinkOutcome): LinkDecision = synchronized(supervisor) { supervisor.after(outcome, clock()) }

    /**
     * The decision after an attempt of [run]'s failed, made under [busy] like
     * the installation of a client, so it is judged against the link as it is
     * now: null when another call -- an ask, an emit, a reply -- brought a link
     * up after this attempt let go of the session. Recording the refusal then
     * would put it after that call's [LinkOutcome.UP], and a drop does not
     * clear it, so a refusal much later would give up on this one's grace.
     */
    private suspend fun decideFailed(outcome: LinkOutcome): LinkDecision? = busy.withLock {
        val current = synchronized(lock) { client }
        if (current != null && alive(current)) null else decide(outcome)
    }

    /** Runs between a failed attempt of [run]'s and its decision; a test brings a link up there. */
    internal var beforeFailedAttemptDecision: (suspend () -> Unit)? = null

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    /** Returns when [current]'s link ends or the session closes. */
    private suspend fun awaitDrop(current: ThalovantClient) {
        val ended = linkOf(current)
        if (ended != null) {
            select<Unit> {
                closing.onAwait {}
                ended.onAwait {}
            }
        } else {
            // A transport of the caller's own says nothing when it drops.
            while (!closing.isCompleted && alive(current)) delay(LINK_POLL_MS)
        }
    }

    /** Until one of [ends] returns, [seconds] pass, or the session closes. */
    private suspend fun awaitAny(seconds: Double, vararg ends: suspend () -> Unit) {
        withTimeoutOrNull(millis(seconds)) {
            val waiting = ends.map { launch { it() } }
            select<Unit> {
                closing.onAwait {}
                for (end in waiting) end.onJoin {}
            }
            for (end in waiting) end.cancel()
        }
    }

    /**
     * Drops [behind], whose link the computer moved away from, once the calls
     * under way on it are over; not when one of them brought up another link
     * meanwhile, and not once the session closes, which sees to it itself.
     */
    private suspend fun leave(behind: ThalovantClient, moves: Moves): Unit = coroutineScope {
        val leaving = launch {
            busy.withLock {
                if (synchronized(lock) { client } !== behind || !moves.leftBehind) return@withLock
                log.fine { "hub link: replaced, the computer slept or changed network" }
                try {
                    drop()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { /* The next attempt closes it again first, and reports it. */ }
            }
        }
        select<Unit> {
            closing.onAwait {}
            leaving.onJoin {}
        }
        leaving.cancel()
    }

    /** The connection under [client] now, by what completes when it ends; null when its transport is not this SDK's. */
    private fun linkOf(client: ThalovantClient): Deferred<Throwable>? =
        (client.transport as? HiveMindWssTransport)?.linkEnded()

    /** Terminal close waits for admitted work before retiring the connection; a few seconds only for an old link's. */
    public suspend fun close() {
        synchronized(lock) { closed=true }
        closing.complete(Unit)
        try {
            coroutineScope {
                // Whoever has the turn can begin to close an old link only now.
                val ending = launch { while (true) { endLeftClose(); delay(LINK_POLL_MS) } }
                busy.withLock {
                    ending.cancelAndJoin()
                    endLeftClose()
                    drop(byCaller = true)
                    synchronized(lock) { listeners.clear() }
                }
            }
        } finally { scope.cancel() }
    }

    private companion object {
        val log: Logger = Logger.getLogger("com.thalovant.sdk.session")

        /** How often [awaitDrop] looks at a transport that cannot say it dropped. */
        const val LINK_POLL_MS: Long = 250
        /** For a cancelled close to end; one that blocks its thread does not. */
        const val LEFT_CANCEL_MS: Long = 250

        fun millis(seconds: Double): Long = (seconds * 1_000).toLong().coerceAtLeast(1)
    }
}

/**
 * Answers one `thalovant.home.request` this session received, on the live
 * link and without waiting behind a running [HubSession.ask], within
 * [hubTimeoutMs] from now; null when no reply could be sent in time. See
 * [ThalovantClient.answerHomeRequest].
 */
public suspend fun HubSession.answerHomeRequest(
    event: ThalovantEvent,
    timeoutMs: Long = ThalovantHome.DEFAULT_HANDLER_TIMEOUT_MS,
    hubTimeoutMs: Long = ThalovantHome.REQUEST_TIMEOUT_MS,
    handler: suspend (HomeRequest) -> HomeAnswer?,
): JsonObject? = answerHomeRequestWith(event, timeoutMs, handler, hubTimeoutMs) { request, payload ->
    reply(request, ThalovantHome.RESPONSE, payload)
}

/**
 * Answers every `thalovant.home.request` this session receives, on every
 * client it builds, until the calling coroutine is cancelled; it never
 * returns otherwise. This is the Home Assistant link:
 *
 * ```
 * val session = HubSession(connect = { ThalovantClient(identity).also { it.connect() } }, warm = false)
 * launch { session.run() }
 * launch {
 *     session.answerHomeRequests { request ->
 *         HomeAnswer(speech = "Turned off the kitchen light.", responseType = ThalovantHome.ACTION_DONE)
 *     }
 * }
 * ```
 *
 * Each request is answered on a coroutine of its own and within [timeoutMs];
 * the reply never waits behind a running [HubSession.ask]. See
 * [ThalovantHome] for the rules every answer keeps.
 */
public suspend fun HubSession.answerHomeRequests(
    timeoutMs: Long = ThalovantHome.DEFAULT_HANDLER_TIMEOUT_MS,
    handler: suspend (HomeRequest) -> HomeAnswer?,
): Nothing = serveHomeRequests(
    subscribe = { listener -> on(ThalovantHome.REQUEST, listener) },
    timeoutMs = timeoutMs,
    handler = handler,
) { request, payload -> reply(request, ThalovantHome.RESPONSE, payload) }
public fun hubHostname(master: String?): String = try {
    val text=master?.trim().orEmpty()
    if(text.isEmpty()) "" else URI(if("://" in text)text else "wss://$text").host.orEmpty()
} catch (_: Exception) { "" }
public data class OriginAttempt(public val host: String,public val connectTimeoutMs: Long,
    public val handshakeSeconds: Double?=null,public val address: String?=null)
/** Build must use a transport-local dial override preserving host and TLS/SNI,
 * and retire a failed attempt before throwing. No process-global resolver edits.
 */
public class OriginPreference(public val address: String,public val handshakeSeconds: Double=1.5,
    public val cooldownSeconds: Double=300.0,private val clock: ()->Double={System.nanoTime()/1_000_000_000.0}) {
    @Volatile private var quietUntil=0.0
    init { require(handshakeSeconds.isFinite() && handshakeSeconds>0 && cooldownSeconds.isFinite() && cooldownSeconds>0) }
    public val coolingDown: Boolean get()=clock()<quietUntil
    public suspend fun <T> connect(options: OriginAttempt,build: suspend (OriginAttempt)->T): T {
        currentCoroutineContext().ensureActive()
        if(address.isNotBlank() && options.host.isNotBlank() && !coolingDown) {
            try { return build(options.copy(address=address,handshakeSeconds=handshakeSeconds)).also { quietUntil=0.0 } }
            catch(error: CancellationException) { throw error }
            catch(_: Exception) { currentCoroutineContext().ensureActive(); quietUntil=clock()+cooldownSeconds }
        }
        return build(options.copy(address=null))
    }
}

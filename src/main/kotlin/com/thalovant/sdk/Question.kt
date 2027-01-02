package com.thalovant.sdk

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A question asked while the link is down for a moment (a hub restart, a
 * network roam) waits for the link and is sent then. It is sent at most once:
 * only a send that failed before its first byte is tried again, because the
 * hub runs every copy it receives -- a light switched twice, two timers.
 */

/** A send that failed before any of it was handed to the socket. */
internal class ThalovantNotSentException(message: String) : ThalovantConnectionException(message)

/** How long a question waits for its link, from the first failure. The caller's own timeout shortens it. */
internal const val QUESTION_WINDOW_MS: Long = 6_000

/** How long before the window ends the last attempt is made, so a link back late in the window is still used. */
private const val QUESTION_LAST_LOOK_MS: Long = 250

/** The waits between two attempts; the last one repeats. */
private val QUESTION_PAUSES_MS = longArrayOf(250, 500, 1_000, 1_500, 2_000)

/**
 * Whether [error] is a link that may come back. A hub that refused the
 * credentials or changed its key ([ThalovantIdentityException]) will say so
 * again, and so will this SDK about a `ws://` address it does not dial
 * ([ThalovantCleartextRefusedException]).
 */
internal fun questionWorthWaitingFor(error: Throwable): Boolean =
    (error is ThalovantConnectionException && error !is ThalovantCleartextRefusedException) ||
        (error is ThalovantTimeoutException && error !is ThalovantNoReplyException)

internal fun questionNotSentInTime(): ThalovantTimeoutException =
    ThalovantTimeoutException("The question's timeout passed before it could be sent; it was not sent.")

internal fun questionLinkNotBackInTime(): ThalovantConnectionException =
    ThalovantConnectionException("The link to the hub did not come back in time to send the question.")

/** Runs [action] with this lock held; throws what [late] returns when the lock is not had within [leftMs]. */
internal suspend fun <T> Mutex.withLockWithin(leftMs: Long, late: () -> Exception, action: suspend () -> T): T {
    val turn = Any()
    try {
        // The time can run out just as the lock is had, so the lock itself is asked.
        withTimeoutOrNull(leftMs) { lock(turn) }
        if (!holdsLock(turn)) throw late()
        return action()
    } finally {
        if (holdsLock(turn)) unlock(turn)
    }
}

/**
 * One question's time: its deadline, on [System.nanoTime], and the one window
 * it may spend getting its link back, opened by its first failure. A session
 * hands it to its client, so neither starts again there, and learns from it
 * when the client spent the window in vain. A question that is not [bounded]
 * was asked with a timeout that is no time at all, for the client to refuse.
 */
internal class QuestionRecovery(private val deadlineNanos: Long, val bounded: Boolean = true) {
    @Volatile
    var wait: QuestionWait? = null
        private set

    /** The question's time passed before it was written; that says nothing against the link. */
    @Volatile
    var heldBack: Boolean = false

    /** Its place in line for the connection's send lock, for the attempt at sending that is running. */
    private var place: SendPlace? = null
    private var left = false

    /**
     * Takes a new place in line, for one attempt at sending; none once the
     * caller has stopped waiting. [gated] when the transport asks the place
     * before it writes, as this SDK's own does.
     */
    fun standInLine(gated: Boolean = false): SendPlace = synchronized(this) {
        if (left) throw CancellationException("The question was given up before it was sent.")
        SendPlace(this, gated).also { place = it }
    }

    /** That attempt wrote nothing and a new link is up: the question is in no line now. */
    fun stepOut(): Unit = synchronized(this) { place = null }

    /** The caller stopped waiting: a question that is not being written never is, and its link is left alone. */
    fun leaveLine() {
        val held = synchronized(this) {
            left = true
            place
        }
        if (held == null) heldBack = true else held.withdraw()
    }

    /** What is left of the timeout, in milliseconds. */
    fun leftMs(): Long = (deadlineNanos - System.nanoTime()) / 1_000_000

    /** What is left to write the question in: until its window ends, when one is open, else its timeout. */
    fun sendLeftMs(): Long = wait?.leftMs() ?: leftMs()

    /** Why it is too late to write the question. */
    fun tooLate(): ThalovantException =
        if (wait?.endsBefore(deadlineNanos) == true) questionLinkNotBackInTime() else questionNotSentInTime()

    fun open(): QuestionWait = wait ?: QuestionWait(deadlineNanos).also { wait = it }
}

/**
 * One question's place in line for the connection's send lock. The time is
 * asked again when its turn comes, before the message is sealed: a sealed
 * message that is not sent would leave a hole in the session's nonces. A
 * context element, so that a transport of the caller's own keeps its signatures.
 */
internal class SendPlace(private val question: QuestionRecovery, private var waiting: Boolean = false) : AbstractCoroutineContextElement(SendPlace) {
    companion object Key : CoroutineContext.Key<SendPlace>

    private var begun = false
    private var withdrawn = false

    /** Runs [write] when [line] is free, or throws once the question may not be written any more. */
    suspend fun <T> inTurn(line: Mutex, write: () -> T): T {
        synchronized(this) { waiting = true }
        return line.withLockWithin(question.sendLeftMs(), ::tooLate) { write() }
    }

    /** The question's turn, with the lock held and nothing sealed yet. */
    fun admit() {
        synchronized(this) {
            if (withdrawn) throw CancellationException("The question was withdrawn before it was sent.")
            if (question.sendLeftMs() > 0) {
                begun = true
                return
            }
        }
        throw tooLate()
    }

    /** The caller stopped waiting: a question still in line is never written, and its link is left alone. */
    fun withdraw(): Unit = synchronized(this) {
        if (!begun && waiting) {
            withdrawn = true
            question.heldBack = true
        }
    }

    private fun tooLate(): Exception {
        withdraw()
        return question.tooLate()
    }
}

/** Whether a link has come up lately enough for a question to wait for the next one. */
internal class LinkProof {
    private var at: Long? = null

    val holds: Boolean get() = synchronized(this) { at != null }

    fun cameUp(): Unit = synchronized(this) { at = System.nanoTime() }

    fun clear(): Unit = synchronized(this) { at = null }

    /** A whole window ended in vain. A link that came up after it opened is newer proof, and stands. */
    fun spent(wait: QuestionWait): Unit = synchronized(this) {
        if (at?.let { it - wait.openedNanos <= 0 } == true) at = null
    }
}

/** One question's window for getting its link back; [deadlineNanos] is the caller's, on [System.nanoTime]. */
internal class QuestionWait(deadlineNanos: Long) {
    /** When it opened. */
    val openedNanos: Long = System.nanoTime()
    private val sendByNanos: Long
    private var step = 0

    /** The window was not shortened by the caller's timeout, so running out of it says the link is gone. */
    private val whole: Boolean

    init {
        val full = openedNanos + QUESTION_WINDOW_MS * 1_000_000
        whole = full - deadlineNanos <= 0
        sendByNanos = if (whole) full else deadlineNanos
    }

    /** A whole window was spent in vain: the link is gone, and the next question does not wait for it. */
    @Volatile
    var ranOut: Boolean = false
        private set

    /** What is left of it, in milliseconds. */
    fun leftMs(): Long = (sendByNanos - System.nanoTime()) / 1_000_000

    fun endsBefore(deadlineNanos: Long): Boolean = sendByNanos - deadlineNanos < 0

    /** Whether it is too late to send the question. */
    fun expired(): Boolean = System.nanoTime() - sendByNanos >= 0

    /**
     * Calls [attempt], pausing before each call, until one succeeds. Throws
     * the last failure once the window is spent (after [onSpent], and with
     * [ranOut] set, when the window was a whole one) or [stopped] says so, and at once a failure that
     * waiting cannot help.
     */
    suspend fun until(cause: Exception, stopped: () -> Boolean, onSpent: () -> Unit, attempt: suspend (budgetMs: Long) -> Unit) {
        var last = cause
        while (true) {
            val now = System.nanoTime()
            val latestMs = (sendByNanos - now) / 1_000_000 - QUESTION_LAST_LOOK_MS
            if (latestMs <= 10) {
                if (whole) {
                    ranOut = true
                    onSpent()
                }
                throw last
            }
            val resume = now + minOf(QUESTION_PAUSES_MS[minOf(step, QUESTION_PAUSES_MS.lastIndex)], latestMs) * 1_000_000
            step++
            while (true) {
                if (stopped()) throw last
                val leftMs = (resume - System.nanoTime()) / 1_000_000
                if (leftMs <= 0) break
                delay(minOf(leftMs, 50))
            }
            val budget = (sendByNanos - System.nanoTime()) / 1_000_000
            if (budget <= 0) continue
            try {
                if (withTimeoutOrNull(budget) { attempt(budget); true } == true) return
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!questionWorthWaitingFor(error)) throw error
                if (!expired()) last = error
            }
        }
    }
}

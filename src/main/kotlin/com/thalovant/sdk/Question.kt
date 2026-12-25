package com.thalovant.sdk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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
 * again.
 */
internal fun questionWorthWaitingFor(error: Throwable): Boolean =
    error is ThalovantConnectionException ||
        (error is ThalovantTimeoutException && error !is ThalovantNoReplyException)

/**
 * The one window a question may spend getting its link back, opened by its
 * first failure. A session hands it to its client, so it does not start again
 * there, and learns from it when the client spent it in vain.
 */
internal class QuestionRecovery(private val deadlineNanos: Long) {
    @Volatile
    var wait: QuestionWait? = null
        private set

    /** The question's time passed before it was written; that says nothing against the link. */
    @Volatile
    var heldBack: Boolean = false

    fun open(): QuestionWait = wait ?: QuestionWait(deadlineNanos).also { wait = it }
}

/** One question's window for getting its link back; [deadlineNanos] is the caller's, on [System.nanoTime]. */
internal class QuestionWait(deadlineNanos: Long) {
    private val sendByNanos: Long
    private var step = 0

    /** The window was not shortened by the caller's timeout, so running out of it says the link is gone. */
    private val whole: Boolean

    init {
        val full = System.nanoTime() + QUESTION_WINDOW_MS * 1_000_000
        whole = full - deadlineNanos <= 0
        sendByNanos = if (whole) full else deadlineNanos
    }

    /** A whole window was spent in vain: the link is gone, and the next question does not wait for it. */
    @Volatile
    var ranOut: Boolean = false
        private set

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

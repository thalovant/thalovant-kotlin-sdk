package com.thalovant.sdk

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tells when this computer or phone has moved: it slept, or its network
 * changed. A link does not survive either, but no word of that comes through:
 * it looks up until its own ping goes unanswered, half a minute later or more.
 */

/** How often to look. */
internal const val LOOK_MS: Long = 2_000

/** A look that took this long by the clock on the wall was a sleep. */
internal const val SLEPT_MS: Long = 20_000

/** The addresses this computer goes out from, for IPv4 and IPv6. */
internal typealias Addresses = Pair<InetAddress?, InetAddress?>

/** Watches for a sleep and for another network, for one [HubSession.run]; not for two at once. */
internal class Moves(
    private val lookMs: Long = LOOK_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val look: () -> Addresses = ::ownAddresses,
) {
    private var here: Addresses? = null
    private var sleptDialling = false

    /** From here on, a move is one away from the network of this moment. */
    suspend fun settle() {
        here = lookNow()
    }

    /**
     * Runs [dial]; a sleep meanwhile is told by the next [during]. Timed look
     * by look: a dial that takes long is not a sleep.
     */
    suspend fun dialling(dial: suspend () -> Unit) {
        var slept = false
        val outcome = coroutineScope {
            val looking = launch(start = CoroutineStart.UNDISPATCHED) {
                while (!slept) {
                    val since = clock()
                    try {
                        delay(lookMs)
                    } finally {
                        slept = clock() - since > SLEPT_MS
                    }
                }
            }
            runCatching { dial() }.also { looking.cancelAndJoin() }
        }
        sleptDialling = slept
        outcome.getOrThrow()
    }

    /**
     * Waits for [ended], for [limitMs] at most, or for a move; whether the
     * computer moved. [ended] is cancelled and called again at every look.
     *
     * After a sleep every timer is due at once, so whatever ends a look, its
     * length is asked for. By the clock on the wall: the other one may stop
     * during a sleep.
     */
    suspend fun during(limitMs: Long, ended: suspend () -> Unit): Boolean {
        if (sleptDialling) {
            sleptDialling = false
            return true
        }
        val startedAt = System.nanoTime()
        while (true) {
            val since = clock()
            val now = lookNow()
            if (now != here) {
                here = now
                return true
            }
            val leftMs = limitMs - (System.nanoTime() - startedAt) / 1_000_000
            val done = withTimeoutOrNull(minOf(leftMs, lookMs)) { ended() } != null
            if (clock() - since > SLEPT_MS) return true
            if (done || leftMs <= lookMs) return false
        }
    }

    /** Off the caller's thread: Android refuses a socket on the main one. */
    private suspend fun lookNow(): Addresses = withContext(Dispatchers.IO) { look() }
}

/**
 * Another address means another network. Nothing is sent: a UDP socket only
 * looks up its way out, towards addresses kept for documentation.
 */
internal fun ownAddresses(): Addresses = towards("192.0.2.1") to towards("2001:db8::1")

private fun towards(far: String): InetAddress? = try {
    DatagramSocket().use { probe ->
        probe.connect(InetSocketAddress(InetAddress.getByName(far), 9))
        // Android keeps quiet about a connect that failed; the address says so.
        probe.localAddress?.takeUnless { it.isAnyLocalAddress }
    }
} catch (_: Exception) {
    null
}

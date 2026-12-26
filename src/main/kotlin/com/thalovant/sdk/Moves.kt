package com.thalovant.sdk

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Tells when this computer or phone has moved: it slept, or its network
 * changed. A link does not survive either, but no word of that comes through:
 * it looks up until its own ping goes unanswered, half a minute later or more.
 */

/** How often to look. */
internal const val LOOK_MS: Long = 2_000

/** Two looks further apart than this by the clock on the wall had a sleep between. */
internal const val SLEPT_MS: Long = 20_000

/** The addresses this computer goes out from, for IPv4 and IPv6. */
internal typealias Addresses = Pair<InetAddress?, InetAddress?>

/**
 * Looks for a sleep and for another network, for one [HubSession.run].
 *
 * A move leaves a link behind when it is seen after that link's dial began,
 * whichever call dialled: so every dial says that it begins.
 */
internal class Moves(
    private val lookMs: Long = LOOK_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val address: () -> Addresses = ::ownAddresses,
) {
    private val looking = Mutex()
    private var here: Addresses? = null
    private var lookedAt = 0L
    private val moves = MutableStateFlow(0)

    /** [seen] when the last dial began. */
    @Volatile private var dialledAfter = 0

    /** How many moves were seen so far. */
    val seen: StateFlow<Int> = moves.asStateFlow()

    /** Whether the computer has moved since the last dial began. */
    val leftBehind: Boolean get() = moves.value != dialledAfter

    /**
     * Looks now. After a sleep every timer is due at once, so this is also for
     * the end of any wait. Timed by the clock on the wall: the other one may
     * stop during a sleep.
     */
    suspend fun look(): Unit = look(dialling = false)

    /** A dial begins: only a move from here on leaves its link behind. */
    suspend fun dialling(): Unit = look(dialling = true)

    /** Off the caller's thread: Android refuses a socket on the main one. */
    private suspend fun look(dialling: Boolean) = looking.withLock {
        withContext(Dispatchers.IO) {
            val place = address()
            val now = clock()
            val moved = here != null && (place != here || now - lookedAt > SLEPT_MS)
            here = place
            lookedAt = now
            val count = moves.value + if (moved) 1 else 0
            if (dialling) dialledAfter = count
            moves.value = count
        }
    }

    /**
     * Looks at every interval, until cancelled: during a dial too. A dial is
     * not timed as a whole, or a long one would pass for a sleep.
     */
    suspend fun keepLooking() {
        while (true) {
            delay(lookMs)
            look()
        }
    }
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

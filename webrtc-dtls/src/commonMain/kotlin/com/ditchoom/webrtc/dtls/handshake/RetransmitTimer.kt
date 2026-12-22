@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * When a flight is sent again (RFC 6347 section 4.2.4, RFC 9147 section 5.8.2). It starts at the RFCs' one second, because
 * nothing is known about the path. The path below may know its round trip ([pathMeasured]), and a flight that is answered after a single
 * transmission measures it as well; from then on the timer starts at twice that, between [SHORTEST] and one second. It doubles up to [LONGEST] and no further, so a
 * message that keeps getting lost has nine tries or more within the 30 s a handshake may take.
 */
internal class RetransmitTimer {
    private sealed interface Flight {
        data object None : Flight

        /** Sent once at [at]: an answer to it measures the round trip. */
        class SentOnce(
            val at: Instant,
        ) : Flight

        /** Sent more than once, so an answer does not say to which transmission it belongs (Karn's rule). */
        data object Repeated : Flight
    }

    private var flight: Flight = Flight.None
    private var interval = FIRST

    /** Where the timer starts, which is also how long the echo of an answer to a finished peer may take. */
    var initial: Duration = FIRST
        private set

    /** The time of the next transmission, or null while nothing is waiting for an answer. */
    var deadline: Instant? = null
        private set

    /** How often the flight was sent again. */
    var repetitions: Int = 0
        private set

    /** How often anything was sent again. */
    var allRepetitions: Int = 0
        private set

    /** A new flight went out. */
    fun sent(now: Instant) {
        repetitions = 0
        flight = Flight.SentOnce(now)
        restart(now)
    }

    /** The same flight went out again. */
    fun repeated(now: Instant) {
        repetitions++
        allRepetitions++
        flight = Flight.Repeated
        interval = minOf(interval * 2, LONGEST)
        deadline = now + interval
    }

    /** The path below has measured its [roundTrip], with checks that verified. The next flight starts from it. */
    fun pathMeasured(roundTrip: Duration) {
        initial = startFrom(roundTrip)
    }

    private fun startFrom(roundTrip: Duration) = (roundTrip * 2).coerceIn(SHORTEST, FIRST)

    /** The peer has proven that the flight reached it. Nothing less counts, or anybody's datagram would set the clock. */
    fun answered(now: Instant) {
        (flight as? Flight.SentOnce)?.let { initial = startFrom(now - it.at) }
        flight = Flight.Repeated
        stop()
    }

    /** The answer is not complete yet, so keep asking for the rest. */
    fun restart(now: Instant) {
        interval = initial
        deadline = now + interval
    }

    fun stop() {
        deadline = null
    }

    companion object {
        /** The first wait for an answer, and so the least time between two repetitions of a peer that has not measured the path. */
        val FIRST: Duration = 1.seconds
        private val SHORTEST: Duration = 100.milliseconds
        private val LONGEST: Duration = 4.seconds
    }
}

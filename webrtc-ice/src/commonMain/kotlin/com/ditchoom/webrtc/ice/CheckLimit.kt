@file:OptIn(ExperimentalTime::class, ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * One limit for the connectivity checks of all agents that share it: one every 5 ms, however many sessions there are. RFC 8445 section 14.2:
 * "the combination of all transactions from all agents (if a given implementation runs several concurrent agents) MUST NOT be sent more often
 * than once every 5 ms". An agent has its own interval beside it, the one the two peers agreed on.
 *
 * The checks an agent starts from its list wait for their turn, and an agent waits for one turn at a time, so none of them holds up the
 * others with a long list.
 *
 * Two things are not held to that sentence:
 * - A check that answers something the peer sent (a triggered one, and the one that nominates) goes at once, because it is what makes a
 *   session on a local network quick. It takes a turn all the same, so the waiting ones go later for it, but all of these together put them off by
 *   no more than [LONGEST_LEAD], so each session has its share. How many one session may send so is bounded for itself ([AtOnce]).
 * - The requests to STUN and TURN servers while gathering are not counted, and those of one session to STUN servers begin its own interval apart. Nor are repetitions and consent checks.
 *
 * Any thread.
 */
@InternalIceApi
public class CheckLimit(
    private val interval: Duration = 5.milliseconds,
) {
    private val free = AtomicReference(Instant.DISTANT_PAST)

    /** Takes the next turn, which is [now] or later. */
    public fun take(now: Instant): Instant {
        while (true) {
            val next = free.load()
            val turn = maxOf(next, now)
            if (free.compareAndSet(next, turn + interval)) return turn
        }
    }

    /** A check goes [now], out of turn. */
    public fun takeAtOnce(now: Instant) {
        while (true) {
            val next = free.load()
            val turn = maxOf(next, now)
            if (turn - now >= LONGEST_LEAD || free.compareAndSet(next, turn + interval)) return
        }
    }

    private companion object {
        /** As long as a session waits between two checks of its own. */
        val LONGEST_LEAD: Duration = 20.milliseconds
    }
}

/**
 * One agent's share of the checks that answer the peer and go at once: [MOST], and then one for each [ta], the interval of its other checks. What
 * is more waits with those. A peer that keeps to that interval too has every check of its answered at once, also when a stall on the way brings many
 * together.
 */
internal class AtOnce(
    private val ta: Duration,
) {
    /** When all of the share is there again. */
    private var whole = Instant.DISTANT_PAST

    /** Whether a check may go at once, which it then has. */
    fun take(now: Instant): Boolean {
        val from = maxOf(whole, now)
        if (from - now > ta * (MOST - 1)) return false
        whole = from + ta
        return true
    }

    private companion object {
        const val MOST = 32
    }
}

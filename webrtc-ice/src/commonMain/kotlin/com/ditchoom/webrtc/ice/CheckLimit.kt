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
 *   session on a local network quick. It takes a turn all the same: the waiting ones go later for it, so the average stays.
 * - The requests to STUN and TURN servers while gathering are not counted. Nor are repetitions and consent checks.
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
}

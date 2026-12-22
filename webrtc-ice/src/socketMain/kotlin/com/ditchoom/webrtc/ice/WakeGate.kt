@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** What a [WakeGate] does to the thread that waits. */
internal interface Wakeable {
    /** Ends the current block, or the next one when none is running. Any thread. */
    fun signal()

    /** Nothing signals any more: what signalling needs can go. Called once. */
    fun release()
}

/**
 * Decides, for one loop that blocks and any thread that wakes it, who does what. No wake is lost: one that comes while the loop runs
 * is kept and stops the next block from beginning, and one that comes while the loop blocks (or is about to) signals it. A wake of a
 * loop that is awake costs no system call.
 *
 * It also owns the end of what signalling uses, a file descriptor that must not be written to once it is closed and given to somebody
 * else: [Wakeable.release] runs when the gate is closed and no [Wakeable.signal] is still in flight, on whichever thread is last.
 */
internal class WakeGate(
    private val sleeper: Wakeable,
) {
    // The two low bits are the loop's state, the rest counts the signals in flight.
    private val state = AtomicInt(RUNNING)

    /** Any thread: what this thread did before the call is seen by the loop before it blocks again. */
    fun wake() {
        while (true) {
            val seen = state.load()
            when (seen and STATE_BITS) {
                RUNNING -> if (state.compareAndSet(seen, seen - RUNNING + WOKEN)) return
                PARKED ->
                    if (state.compareAndSet(seen, seen - PARKED + WOKEN + ONE_SIGNAL)) {
                        sleeper.signal()
                        signalled()
                        return
                    }
                else -> return // woken already, or closed
            }
        }
    }

    private fun signalled() {
        while (true) {
            val seen = state.load()
            if (state.compareAndSet(seen, seen - ONE_SIGNAL)) {
                if (seen - ONE_SIGNAL == CLOSED) sleeper.release()
                return
            }
        }
    }

    /** The loop: whether it may block now. If not, a wake came since the last block, and it is used up. */
    fun arm(): Boolean {
        while (true) {
            val seen = state.load()
            when (seen and STATE_BITS) {
                RUNNING -> if (state.compareAndSet(seen, seen - RUNNING + PARKED)) return true
                PARKED -> return true
                WOKEN -> if (state.compareAndSet(seen, seen - WOKEN + RUNNING)) return false
                else -> return false
            }
        }
    }

    /** The loop: it blocks no longer and looks at everything next, so a wake from before now is used up. */
    fun disarm() {
        while (true) {
            val seen = state.load()
            if (seen and STATE_BITS == CLOSED || state.compareAndSet(seen, seen - (seen and STATE_BITS) + RUNNING)) return
        }
    }

    /** The loop, once: nothing blocks any more, and wakes do nothing from now on. */
    fun close() {
        while (true) {
            val seen = state.load()
            val closed = seen - (seen and STATE_BITS) + CLOSED
            if (state.compareAndSet(seen, closed)) {
                if (closed == CLOSED) sleeper.release()
                return
            }
        }
    }

    private companion object {
        const val RUNNING = 0
        const val PARKED = 1
        const val WOKEN = 2
        const val CLOSED = 3
        const val STATE_BITS = 3
        const val ONE_SIGNAL = 4
    }
}

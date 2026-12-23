package com.ditchoom.webrtc

import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * When to ask for the restart that takes a working connection to the network the system has gone over to: at once. Each such restart costs the
 * application an exchange over its signalling, so while the system goes to and fro the next one waits, first [FIRST_PAUSE] and then twice as long
 * each time up to [LONGEST_PAUSE], and is asked for only if it is still [wanted] then. After [LONGEST_PAUSE] without one the next is at once again.
 *
 * It only ever adds a restart. When nobody carries that out, the pair in use goes on, and [RestartPolicy] asks when it falls silent.
 *
 * @param now the session's clock.
 */
internal class MovePolicy(
    private val now: suspend () -> Nanos,
    private val wanted: suspend () -> Boolean,
    private val ask: () -> Unit,
) {
    private val news = Channel<Unit>(Channel.CONFLATED)

    /** Something has changed that [wanted] depends on. */
    fun look() {
        news.trySend(Unit)
    }

    private sealed interface Last {
        data object None : Last

        class Asked(
            val at: Nanos,
        ) : Last
    }

    suspend fun run() {
        var last: Last = Last.None
        var pause = FIRST_PAUSE
        for (new in news) {
            val since = (last as? Last.Asked)?.let { (now().raw - it.at.raw).nanoseconds } ?: Duration.INFINITE
            val isFirst = since >= LONGEST_PAUSE
            if (!isFirst) delay(pause - since)
            if (!wanted()) continue
            ask()
            pause = if (isFirst) FIRST_PAUSE else minOf(pause * 2, LONGEST_PAUSE)
            last = Last.Asked(now())
        }
    }

    companion object {
        val FIRST_PAUSE: Duration = 1.seconds
        val LONGEST_PAUSE: Duration = 30.seconds
    }
}

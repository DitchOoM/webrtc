package com.ditchoom.webrtc

import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * When an [IceRestartPolicy] asks for a restart. Each time costs the application an exchange over its signalling, so there is [FLOOR] between any
 * two, whatever they are for. While the path is lost it asks again after a restart that did not help, with a pause that grows from
 * [FIRST_PAUSE] to [LONGEST_PAUSE], and for no longer than [patience] after the loss: the connection ends with the last attempt.
 *
 * A signal from the network ([restartWouldHelp]) comes before the pause is over. It only makes a try earlier; it ends nothing.
 *
 * @param now the session's clock.
 * @param spread from 0 to 1, another one for each connection, so that those a server has lost at once do not all come back at once.
 */
internal class RestartPolicy(
    private val states: Flow<PeerConnectionState>,
    private val patience: Duration,
    private val spread: Double,
    private val now: suspend () -> Nanos,
    private val ask: suspend () -> Unit,
) {
    private val hints = MutableStateFlow(0)
    private var seen = 0

    /** The network has changed in a way that lets a restart find a path. */
    fun restartWouldHelp() = hints.update { it + 1 }

    private sealed interface Loss {
        data object None : Loss

        class Since(
            val time: Nanos,
        ) : Loss
    }

    private var loss: Loss = Loss.None

    private enum class Next { Ask, Settled }

    suspend fun run() {
        var pause = FIRST_PAUSE
        while (true) {
            when (next()) {
                Next.Settled -> {
                    loss = Loss.None
                    pause = FIRST_PAUSE
                }
                Next.Ask -> {
                    seen = hints.value
                    val worked = states.first().let { it is PeerConnectionState.Connected || it is PeerConnectionState.Restarting }
                    ask()
                    delay(FLOOR)
                    withTimeoutOrNull(pause * (1 + spread * SPREAD) - FLOOR) {
                        combine(states, hints) { state, hint -> state is PeerConnectionState.Connected || hint != seen }.first { it }
                    }
                    // A move away from a path that works is no attempt that failed: a loss after it is asked about as soon as any.
                    if (!worked) pause = minOf(pause * 2, LONGEST_PAUSE)
                }
            }
        }
    }

    /** Waits until there is something to do. */
    private suspend fun next(): Next {
        while (true) {
            val (state, hint) = combine(states, hints, ::Pair).first { (state, hint) -> hint != seen || isLoss(state) || isOver(state) }
            if (isOver(state) && hint == seen) return Next.Settled
            if (hint != seen) return Next.Ask
            val since = loss
            when {
                since !is Loss.Since -> loss = Loss.Since(now())
                (now().raw - since.time.raw).nanoseconds < patience -> return Next.Ask
                // The connection ends when the last attempt has had its time, unless the network brings something new.
                else -> combine(states, hints) { s, h -> s is PeerConnectionState.Connected || h != seen }.first { it }
            }
        }
    }

    private fun isLoss(state: PeerConnectionState) = state is PeerConnectionState.Lost

    private fun isOver(state: PeerConnectionState) = loss is Loss.Since && state is PeerConnectionState.Connected

    companion object {
        /** Between two requests. */
        val FLOOR = 500.milliseconds
        val FIRST_PAUSE = 1.seconds
        val LONGEST_PAUSE = 30.seconds

        /** How much of a pause [spread] can add. */
        const val SPREAD = 0.2
    }
}

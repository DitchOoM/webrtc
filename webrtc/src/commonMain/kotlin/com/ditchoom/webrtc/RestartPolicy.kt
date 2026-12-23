package com.ditchoom.webrtc

import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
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
 * Something new ([restartWouldHelp]) comes before the pause is over, and the pauses begin again after it. It only makes a try earlier; it ends nothing. A
 * [RestartReason] that a restart was asked for already is nothing new, whatever the state of the connection: it waits for the pause, which doubles each time.
 * That holds for each reason since the connection was last well, so a network that comes and goes between two sets of addresses is asked for less and less.
 *
 * A restart is over when it has brought another pair, or when the connection is well after the pause and nothing speaks for one more. A restart that ended on
 * the pair there was, with its reason still told, has not helped, and counts so.
 *
 * @param now the session's clock.
 * @param holds whether a reason that had to wait still holds.
 * @param spread from 0 to 1, another one for each connection, so that those a server has lost at once do not all come back at once.
 */
internal class RestartPolicy(
    private val states: Flow<PeerConnectionState>,
    private val patience: Duration,
    private val spread: Double,
    private val now: suspend () -> Nanos,
    private val holds: suspend (RestartReason) -> Boolean = { true },
    private val ask: suspend () -> Unit,
) {
    /** What was told since the last request: one restart is for all of it. */
    private val hints = MutableStateFlow<Set<RestartReason>>(emptySet())

    /** A restart may find a path, for [reason]. */
    fun restartWouldHelp(reason: RestartReason) {
        hints.update { it + reason }
    }

    /** All that restarts were asked for since the connection was last well. */
    private var askedFor: Set<RestartReason> = emptySet()

    /** What the last one was for. */
    private var lastFor: Set<RestartReason> = emptySet()

    /** The state the connection was in then. */
    private var askedIn: PeerConnectionState = PeerConnectionState.New

    private fun isNews(hint: Set<RestartReason>): Boolean = hint.any { it !in askedFor }

    private sealed interface Loss {
        data object None : Loss

        class Since(
            val time: Nanos,
        ) : Loss
    }

    private var loss: Loss = Loss.None

    private sealed interface Next {
        /** There is a path again. */
        data object Settled : Next

        /** The path is lost, and nothing is new. */
        data object AgainForTheLoss : Next

        data object Told : Next
    }

    suspend fun run() {
        var pause = FIRST_PAUSE
        while (true) {
            when (next()) {
                Next.Settled -> {
                    pause = FIRST_PAUSE
                    settle()
                    continue
                }
                Next.AgainForTheLoss -> lastFor = emptySet()
                Next.Told -> {
                    val told = hints.getAndUpdate { emptySet() }
                    if (isNews(told)) {
                        pause = FIRST_PAUSE
                    } else if (told.none { holds(it) }) {
                        if (isWell(states.first())) {
                            pause = FIRST_PAUSE
                            settle()
                        }
                        continue
                    }
                    lastFor = told
                    askedFor = askedFor + told
                }
            }
            askedIn = states.first()
            ask()
            delay(FLOOR)
            val after =
                withTimeoutOrNull(pause * (1 + spread * SPREAD) - FLOOR) {
                    combine(states, hints, ::Pair).first { (state, hint) -> isNews(hint) || hasMoved(state) }.first
                } ?: askedIn
            if (hasMoved(after) || (isWell(states.first()) && hints.value.isEmpty())) {
                pause = FIRST_PAUSE
                settle()
            } else if (lastFor.none { it is RestartReason.Move }) {
                // A move away from a path that works is no attempt that failed: a loss after it is asked about as soon as any.
                pause = minOf(pause * 2, LONGEST_PAUSE)
            }
        }
    }

    /** The same reason may come again and is news then, but not the one that came while the restart was under way. */
    private fun settle() {
        loss = Loss.None
        hints.update { it - askedFor }
        askedFor = emptySet()
    }

    /** Waits until there is something to do. */
    private suspend fun next(): Next {
        while (true) {
            val (state, hint) =
                combine(states, hints, ::Pair).first { (state, hint) -> hint.isNotEmpty() || isLoss(state) || isOver(state) }
            if (isOver(state)) return Next.Settled
            if (hint.isNotEmpty()) return Next.Told
            val since = loss
            when {
                since !is Loss.Since -> loss = Loss.Since(now())
                (now().raw - since.time.raw).nanoseconds < patience -> return Next.AgainForTheLoss
                // The connection ends when the last attempt has had its time, unless the network brings something new.
                else -> combine(states, hints) { s, h -> isWell(s) || h.isNotEmpty() }.first { it }
            }
        }
    }

    /** The restart has brought a pair: not the one there was, which stays in use until then. */
    private fun hasMoved(state: PeerConnectionState) = isWell(state) && state != askedIn

    private fun isWell(state: PeerConnectionState) = state is PeerConnectionState.Connected

    private fun isLoss(state: PeerConnectionState) = state is PeerConnectionState.Lost

    private fun isOver(state: PeerConnectionState) = (loss is Loss.Since && isWell(state)) || (askedFor.isNotEmpty() && hasMoved(state))

    companion object {
        /** Between two requests. */
        val FLOOR = 500.milliseconds
        val FIRST_PAUSE = 1.seconds
        val LONGEST_PAUSE = 30.seconds

        /** How much of a pause [spread] can add. */
        const val SPREAD = 0.2
    }
}

package com.ditchoom.webrtc

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.after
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

/**
 * When an [IceRestartPolicy] asks for a restart. How long to wait is not decided here: that is [decide]'s, the plan by which a session over TCP or QUIC
 * dials again. A restart is this connection's dial, and a path that is lost, or a restart that found none, is the end it is asked about: it waits ever
 * longer after each, 30 seconds at most, and no longer than [patience] after the loss. The first restart does not wait. The wait begins when the attempt has ended, which a restart
 * does by itself ([com.ditchoom.webrtc.ice.IceConfig.establishmentTimeout]); one that is under way is not cut short by the next.
 *
 * Something new ([restartWouldHelp]) is the plan's hint: it is asked for at once, [Reconnect.hintPace] after the last request at the earliest, and the
 * waits begin again after it. It only makes a try earlier; it ends nothing. A [RestartReason] that a restart was asked for already is nothing new,
 * whatever the state of the connection, and waits as a loss does. That holds for each reason since the connection was last well, so a network that comes
 * and goes between two sets of addresses is asked for less and less.
 *
 * A restart is over when it has brought another pair, or when the connection has been well for [Reconnect.stableAfter] and nothing speaks for one more. A
 * restart that ended on the pair there was, with its reason still told, has not helped, and counts so.
 *
 * @param now the session's clock.
 * @param holds whether a reason that had to wait still holds.
 */
internal class RestartPolicy(
    private val states: Flow<PeerConnectionState>,
    private val patience: Duration,
    private val now: suspend () -> Nanos,
    private val decide: ReconnectDecide = Reconnect.Exponential,
    private val holds: suspend (RestartReason) -> Boolean = { true },
    private val ask: suspend () -> Unit,
) {
    /** With half the pace for hints of every session: a phone that leaves Wi-Fi has a second address some hundred milliseconds after the first. */
    private val plan = Reconnect.with(decide).withHintPace(HINT_PACE)

    /** What was told since the last request: one restart is for all of it. */
    private val hints = MutableStateFlow<Set<RestartReason>>(emptySet())

    /** A restart may find a path, for [reason]. */
    fun restartWouldHelp(reason: RestartReason) {
        hints.update { it + reason }
    }

    /** All that restarts were asked for since the connection was last well. */
    private var askedFor: Set<RestartReason> = emptySet()

    /** The last request, or that there was none. */
    private sealed interface Last {
        data object None : Last

        /** [state] is the one the connection was in then. */
        class Asked(
            val at: Nanos,
            val state: PeerConnectionState,
        ) : Last
    }

    private var last: Last = Last.None

    /** Requests in a row that did not help. A move away from a path that works is none of them: a loss after it is asked about as soon as any. */
    private var tries = 0

    private sealed interface Loss {
        data object None : Loss

        /** The path is lost, first at [since], and the attempt that was under way last ended at [ended]. */
        class Of(
            val since: Nanos,
            val ended: Nanos,
        ) : Loss

        /** A restart is under way for a path that was lost at [since]. */
        class Sought(
            val since: Nanos,
        ) : Loss
    }

    private var loss: Loss = Loss.None

    /** A restart that finds nothing beside a pair that works ends without a loss, and the wait begins then as well. */
    private sealed interface Attempt {
        data object None : Attempt

        data object UnderWay : Attempt

        class Ended(
            val at: Nanos,
        ) : Attempt
    }

    private var attempt: Attempt = Attempt.None

    /** The connection and what was told, at one moment. */
    private data class Seen(
        val state: PeerConnectionState,
        val told: Set<RestartReason>,
    )

    private val seen: Flow<Seen> = combine(states, hints, ::Seen)

    private sealed interface Next {
        /** There is a path again. */
        data object Settled : Next

        /** Whatever was told is due, the path that is lost, or both. */
        data object Ask : Next
    }

    suspend fun run() {
        while (true) {
            when (next()) {
                Next.Settled -> settle()
                Next.Ask -> request()
            }
        }
    }

    private suspend fun request() {
        val told = hints.getAndUpdate { emptySet() }
        val state = states.first()
        if (told.any { it !in askedFor }) {
            tries = 0
        } else if (state !is PeerConnectionState.Lost && told.none { holds(it) }) {
            if (isWell(state)) settle()
            return
        }
        askedFor = askedFor + told
        if (told.none { it is RestartReason.Move }) tries++
        ask()
        last = Last.Asked(now(), state)
    }

    /** The same reason may come again and is news then, but not the one that came while the restart was under way. */
    private fun settle() {
        loss = Loss.None
        tries = 0
        hints.update { it - askedFor }
        askedFor = emptySet()
    }

    /** Waits until there is something to do. */
    private suspend fun next(): Next {
        while (true) {
            val at = now()
            val here = seen.first()
            follow(here.state, at)
            if (isOver(here.state)) return Next.Settled
            val due =
                when {
                    here.told.any { it !in askedFor } -> Due.At(notBefore(at))
                    here.told.isNotEmpty() -> planned(at)
                    here.state is PeerConnectionState.Lost -> if (isPatient(at)) planned(at) else Due.Never
                    else -> Due.Never
                }
            val rest = restsAt(here)
            if (due is Due.At && due.time.raw <= at.raw) return Next.Ask
            if (rest is Due.At && rest.time.raw <= at.raw) return Next.Settled
            awaitChange(here, at, due, rest)
        }
    }

    private sealed interface Due {
        data object Never : Due

        class At(
            val time: Nanos,
        ) : Due
    }

    /** Until something is another than [here], or one of [times] has come. */
    private suspend fun awaitChange(
        here: Seen,
        at: Nanos,
        vararg times: Due,
    ) {
        val first = times.mapNotNull { (it as? Due.At)?.time?.raw }.minOrNull()
        val time = if (first == null) Duration.INFINITE else (first - at.raw).nanoseconds
        withTimeoutOrNull(time) { seen.first { it != here } }
    }

    private fun follow(
        state: PeerConnectionState,
        at: Nanos,
    ) {
        if (state is PeerConnectionState.Restarting) {
            attempt = Attempt.UnderWay
        } else if (attempt == Attempt.UnderWay) {
            attempt = Attempt.Ended(at)
        }
        val before = loss
        loss =
            when (before) {
                Loss.None -> if (state is PeerConnectionState.Lost) Loss.Of(at, at) else before
                is Loss.Of -> if (state is PeerConnectionState.Lost) before else Loss.Sought(before.since)
                is Loss.Sought -> if (state is PeerConnectionState.Lost) Loss.Of(before.since, at) else before
            }
    }

    /** The connection ends when its patience does, unless something new from the network brings a path. */
    private fun isPatient(at: Nanos): Boolean = (loss as? Loss.Of)?.let { (at.raw - it.since.raw).nanoseconds < patience } != false

    /** At once for a path that has just been lost, which is news too. Then what the plan says of an attempt that did not help: it ended when the path was lost again, or was never begun since the request. */
    private fun planned(at: Nanos): Due {
        if (tries == 0) return Due.At(notBefore(at))
        val asked = (last as? Last.Asked)?.at?.raw ?: 0
        val ended = maxOf(asked, (loss as? Loss.Of)?.ended?.raw ?: 0, (attempt as? Attempt.Ended)?.at?.raw ?: 0)
        val floor = notBefore(at)
        return decide.decide(NoWay, tries, Nanos(ended)).fold({ Due.Never }) { Due.At(Nanos(maxOf(it.raw, floor.raw))) }
    }

    private fun notBefore(at: Nanos): Nanos = (last as? Last.Asked)?.at?.after(plan.hintPace) ?: at

    /** When a restart that brought no other pair counts as one that helped, if nothing more is told. */
    private fun restsAt(here: Seen): Due {
        val asked = last as? Last.Asked ?: return Due.Never
        val rests = askedFor.isNotEmpty() && here.told.isEmpty() && isWell(here.state)
        return if (rests) Due.At(asked.at.after(plan.stableAfter)) else Due.Never
    }

    /** The restart has brought a pair: not the one there was, which stays in use until then. */
    private fun hasMoved(state: PeerConnectionState) = isWell(state) && state != (last as? Last.Asked)?.state

    private fun isWell(state: PeerConnectionState) = state is PeerConnectionState.Connected

    private fun isOver(state: PeerConnectionState) = (loss != Loss.None && isWell(state)) || (askedFor.isNotEmpty() && hasMoved(state))

    /** How the plan is told that there is no path. */
    @OptIn(ProtocolAuthor::class)
    private object NoWay : Failure {
        override val kind: FailureKind get() = FailureKind.noConnection

        override fun toString(): String = "Failure/WebRtc/NoWay"
    }

    companion object {
        val HINT_PACE: Duration = 500.milliseconds
    }
}

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.time.Duration
import kotlin.time.ExperimentalTime

/**
 * An input to the sans-io [IceAgent] (ARCHITECTURE §5.1). The driver owns I/O and the clock; it feeds these and
 * applies the returned [IceOutput]s. Every event carries `now` at the call site — the core never reads
 * a clock — so the whole agent runs under `runTest` virtual time.
 */
@InternalIceApi
public sealed interface IceEvent {
    /**
     * A gathering driver produced a local candidate (host / srflx / relay) for the generation of ours that [generation] names; untagged
     * means the newest. One for a generation that is gone is ignored.
     */
    @InternalIceApi
    public data class AddLocalCandidate(
        public val candidate: IceCandidate,
        public val generation: CandidateGeneration = CandidateGeneration.Untagged,
    ) : IceEvent

    /**
     * Trickle (RFC 8838) delivered a remote candidate from signaling, for the ICE generation named by
     * [generation] (RFC 8838 §3.1).
     *
     * [CandidateGeneration.Untagged] — the default, and what every peer that carries no `ufrag` sends —
     * means *"the generation that is current when you read this"*, which is exactly how a candidate was
     * handled before the tag existed. A [CandidateGeneration.Tagged] one is routed instead: applied if it
     * names the applied remote generation, discarded if it names one already superseded, and **held**
     * until it is applied if it names one not yet signaled. Holding is what closes the restart window —
     * a candidate for the new generation that overtakes the offer announcing it is no longer naturalized
     * into the outgoing generation and lost with it.
     */
    @InternalIceApi
    public data class AddRemoteCandidate(
        public val candidate: IceCandidate,
        public val generation: CandidateGeneration = CandidateGeneration.Untagged,
    ) : IceEvent

    /**
     * The remote agent's ufrag/pwd arrived (from the SDP offer/answer). Pairing can begin. When a [Restart] has proposed a generation,
     * these are the answer to it, and it becomes the current one.
     */
    @InternalIceApi
    public data class SetRemoteCredentials(
        public val credentials: IceCredentials,
        /** The check interval the same description proposes. */
        public val ta: Duration = IceConfig.UNSAID_TA,
    ) : IceEvent

    /**
     * A datagram arrived on the socket bound to [localBase], from [source]. The agent decodes it as a
     * STUN connectivity check (request/response); anything else is ignored (the driver routes DTLS/app
     * data elsewhere). [data] is a borrowed view valid only for this call.
     */
    @InternalIceApi
    public data class DatagramReceived(
        public val localBase: TransportAddress,
        public val source: TransportAddress,
        public val data: ReadBuffer,
    ) : IceEvent

    /** The driver's timer reached [IceAgent.nextDeadline] — run all checks/retransmits/consent due now. */
    @InternalIceApi
    public data object TimerFired : IceEvent

    /**
     * A **hint** that the path may have failed: an ICMP error on the selected pair, a send the system refused, the loss of another local end. It only has
     * the pair checked, beside the checks for consent, unless it is being checked already; it never fails a pair, revokes consent or ends the
     * connection, because the signal is old by the time it is read and data may still flow. The agent's own timers decide.
     */
    @InternalIceApi
    public data object PathHint : IceEvent

    /**
     * Something that lets the pair in use be asked at once, instead of after the pause that is running. Like [PathHint] it decides nothing, and
     * however many there are, two checks are never closer than half a second.
     */
    @InternalIceApi
    public class Sign(
        public val of: PathSign,
    ) : IceEvent

    /**
     * The system did not let what we gave it for [remote] leave [localBase]. It does so for good (a firewall, a privacy setting) and it does so once:
     * Linux refuses one of two first datagrams that cross on the same host. So a check among it is sent once more after the check interval, and
     * after that it waits for its repetitions like any other.
     */
    @InternalIceApi
    public data class CheckNotPermitted(
        public val localBase: TransportAddress,
        public val remote: TransportAddress,
    ) : IceEvent

    /**
     * The local ends of the current generation whose base is not in [kept] are closed, because the agent does not need them any more
     * ([IceAgent.neededEnds]). Their candidates and pairs are gone.
     */
    @InternalIceApi
    public class LocalEndsFreed(
        public val kept: Set<TransportAddress>,
    ) : IceEvent

    /**
     * The local end [base] is gone for good: its socket is closed, or the relay behind it was given up. Its candidates and pairs go with it in
     * every generation. This is a fact and no hint, so a pair in use on it is left at once: for the best other pair both sides have agreed on, or
     * for none ([IceFailureReason.LocalEndLost]). While a restart looks for its pair, that one carries the data from now on.
     */
    @InternalIceApi
    public class LocalEndLost(
        public val base: TransportAddress,
    ) : IceEvent

    /**
     * The generation of ours that [generation] names (untagged: the newest) is there to move the data to one of [addresses], on which it has an
     * end. They get a head start before its other ends; after it, or without a pair by then, every end counts the same.
     */
    @InternalIceApi
    public class Prefer(
        public val addresses: Set<IpAddress>,
        public val generation: CandidateGeneration = CandidateGeneration.Untagged,
    ) : IceEvent

    /**
     * The generation of ours that [generation] names (untagged: the newest) has no local end and none is coming: gathering ended with
     * nothing, or every end it had is gone. Without a nominated pair that is the end of the generation
     * ([IceFailureReason.NoLocalCandidates]): at once, or, while a restart's outgoing pair still carries data, when the establishment
     * limit has passed since the peer answered the restart. With a nominated pair, consent decides.
     */
    @InternalIceApi
    public data class NoLocalEnds(
        public val generation: CandidateGeneration = CandidateGeneration.Untagged,
    ) : IceEvent

    /**
     * Propose an ICE restart (RFC 8445 section 9): [generation] stands beside the current one, which goes on in every respect: it
     * checks, keeps its consent and carries data. The proposed one takes local candidates and answers checks that come early.
     * [SetRemoteCredentials] is the peer's answer and puts it in the current one's place; the outgoing pair then carries data until
     * the new generation nominates ([IcePath.Restarting]). It inherits the role (section 6.1.1). A second [Restart] before the answer
     * replaces the proposal.
     */
    @InternalIceApi
    public class Restart(
        public val generation: IceGeneration,
    ) : IceEvent

    /** The proposed restart is withdrawn with the description that announced it. Without one, nothing happens. */
    @InternalIceApi
    public data object RollbackRestart : IceEvent
}

/**
 * Where application traffic (DTLS/SCTP) rides, as a sealed set of the three genuinely distinct
 * situations an ICE agent can be in. This replaces a `CandidatePair?`, which overloaded null with two
 * unrelated meanings — "nothing nominated yet" and "restarting, keep using the old pair" — and so made
 * the restart window unrepresentable except as a silently-stale field (DESIGN_PRINCIPLES §2).
 */
@InternalIceApi
public sealed interface IcePath {
    /** No pair nominated in this generation — app data has nowhere to go (DTLS/SCTP have not started). */
    @InternalIceApi
    public data object Unnominated : IcePath

    /** [pair] is nominated and carries app data. */
    @InternalIceApi
    public data class Nominated(
        public val pair: CandidatePair,
    ) : IcePath

    /**
     * An ICE restart is proposed, or agreed and not nominated yet, so app data **continues on [previous]**, whose socket stays bound
     * (RFC 8445 §9).
     */
    @InternalIceApi
    public data class Restarting(
        public val previous: CandidatePair,
    ) : IcePath
}

/**
 * A side effect the driver must perform for the [IceAgent]. The core returns these from `handle`; it
 * never touches a socket itself. Exhaustive and sealed so a driver `when`s over it with no `else`.
 */
@InternalIceApi
public sealed interface IceOutput {
    /**
     * Send [data] from the socket bound to [fromBase] to [to] — a connectivity check, its response, or a
     * consent refresh. The driver maps [fromBase] to the [AddressedDatagramChannel][com.ditchoom.buffer.flow.AddressedDatagramChannel]
     * it gathered that candidate on.
     *
     * **[data] is the driver's to release once it has been sent**, and the send is the last read of it.
     * It is not always a fresh allocation: a *retransmitted* check hands out another view of the request
     * its `StunTransaction` still holds, so releasing it returns the view rather than the request, and
     * the request itself goes back when that transaction reaches a terminal. Either way the rule at this
     * seam is the same one — send it, then release it — which is what keeps a session that checks every
     * consent interval from growing for as long as it stays up.
     */
    @InternalIceApi
    public data class Transmit(
        public val fromBase: TransportAddress,
        public val to: TransportAddress,
        public val data: ReadBuffer,
    ) : IceOutput

    /** The ICE connection state changed (RFC 8445 §6.1.2.6, JSEP `iceConnectionState`). */
    @InternalIceApi
    public data class ConnectionStateChanged(
        public val state: IceConnectionState,
    ) : IceOutput

    /**
     * Where application traffic rides changed to [path]. The DTLS/SCTP layer sends over
     * `pair.local.base → pair.remote.address` for both [IcePath.Nominated] and [IcePath.Restarting] —
     * the two states differ in which generation owns the pair, not in whether data flows.
     */
    @InternalIceApi
    public data class PathChanged(
        public val path: IcePath,
    ) : IceOutput

    /**
     * The local end [base] is gone: the TURN server refused to keep the allocation it belongs to, or the link under it was lost.
     * Nothing leaves from [base] any more and nothing arrives on it. What that means for the connection is in its state
     * ([IceEvent.LocalEndLost]); the application decides what to do (gather again, [IceEvent.Restart]).
     */
    @InternalIceApi
    public data class LocalEndLost(
        public val base: TransportAddress,
    ) : IceOutput

    /**
     * A trickled remote candidate was deliberately **not** added, and [reason] says why (RFC 8838 §3.1).
     *
     * The driver has nothing to *do* with this — no socket to touch, no state to change — which is
     * precisely why it is an output rather than an internal `return`. A candidate dropped in silence is
     * indistinguishable from one that never arrived, so the one path that throws candidates away on
     * purpose is the one path that has to say so; the fixtures for superseded and overflowing candidates
     * assert on this, and could not exist otherwise.
     */
    @InternalIceApi
    public data class RemoteCandidateDiscarded(
        public val candidate: IceCandidate,
        public val reason: CandidateDiscardReason,
    ) : IceOutput
}

/**
 * The ICE connection state (RFC 8445 §6.1.2.6 checklist state, surfaced as JSEP `iceConnectionState`).
 * A sealed hierarchy where each state carries exactly the data valid in it — no `connected: Boolean`
 * plus a nullable pair (which could encode "connected but no pair"); the illegal combinations are
 * simply unrepresentable (DESIGN_PRINCIPLES §2).
 */
@InternalIceApi
public sealed interface IceConnectionState {
    /** No checks started yet — awaiting candidates and remote credentials. */
    @InternalIceApi
    public data object New : IceConnectionState

    /** At least one pair is being checked; no nominated pair yet. */
    @InternalIceApi
    public data object Checking : IceConnectionState

    /** A valid pair has been nominated and is usable for data — [selected] is that pair. */
    @InternalIceApi
    public data class Connected(
        public val selected: CandidatePair,
    ) : IceConnectionState

    /** Connected **and** the checklist is finished (nothing left to check) — the steady state. */
    @InternalIceApi
    public data class Completed(
        public val selected: CandidatePair,
    ) : IceConnectionState

    // There is deliberately no `Disconnected` case (the W3C `RTCIceConnectionState` "disconnected" value:
    // connectivity lost but possibly recoverable). This agent never emitted one, and after RFC 7675
    // revocation was made terminal it cannot: §5.1 says "the same ICE credentials MUST NOT be used on the
    // affected 5-tuple again ... a new session, or an ICE restart, is needed", so consent loss goes
    // straight to [Failed] with [IceFailureReason.ConsentExpired] and recovery runs through
    // [IceEvent.Restart]. A state meaning "may recover if a check succeeds again" describes exactly the
    // resurrection that made consent expiry non-terminal in the first place — so modelling it would be
    // modelling a bug. A consumer that wants the W3C vocabulary maps [Failed] to "failed"; nothing is lost.

    /** ICE gave up — the typed reason (no pairs, all failed, consent expired). */
    @InternalIceApi
    public data class Failed(
        public val reason: IceFailureReason,
    ) : IceConnectionState
}

/**
 * Release a buffer whose last read was the send that just completed — see [IceOutput.Transmit].
 *
 * Mirrors `webrtc-stun`'s own release helper: buffer's read-side APIs answer [ReadBuffer], and only
 * something with memory to give back has anything to do, so a view that was never ours is a no-op rather
 * than an error. `send` is a suspending call that has finished writing by the time it returns, which is
 * what makes releasing here safe on a real socket and not only on the in-memory vnet.
 *
 * The body delegates to buffer's own [freeIfNeeded] rather than hand-rolling
 * `if (this is PlatformBuffer) freeNativeMemory()`. Behaviourally identical today — every releasable type
 * buffer defines ([com.ditchoom.buffer.pool.TrackedSlice], `OwnerTransferringSlice`) is a
 * [PlatformBuffer] that *overrides* `freeNativeMemory()` to do the right thing, `TrackedSlice` routing it
 * to `releaseToPool()` so the parent's refcount is what moves. The difference is what happens next: a
 * future `PoolReleasable` that is **not** a [PlatformBuffer] would be silently skipped by the hand-rolled
 * test and handled by this one, and a silent skip is precisely the shape of DitchOoM/socket#277.
 */
internal fun ReadBuffer.releaseAfterSend() {
    freeIfNeeded()
}

/**
 * Release a **received** datagram whose last reader has finished with it.
 *
 * ## The ownership rule this enforces
 *
 * A received payload has exactly one owner at a time, and the loop that received it starts as that
 * owner. From there a loop does one of two things, never both:
 *
 * - **Consumes it** — decodes, reads what it needs, and calls this before its next iteration.
 * - **Transfers it** — hands it across a queue, a channel or a `CompletableDeferred`, after which the
 *   *receiver* owns it and calls this. Every transfer point in this module names the rule.
 *
 * A decoded attribute is **not** a third case: `RawAttribute` over a parsed message is a slice of the
 * datagram with `owned = false`, precisely because "freeing that would hand the rest of the parse a view
 * of reclaimed memory". Borrows are never released; they simply must not outlive the owner.
 *
 * ## Why this is not the same function as [releaseAfterSend]
 *
 * They compile to the same call today and are deliberately kept apart, because they are answerable to
 * different arguments and will not stay identical. [releaseAfterSend]'s safety rests on `send` having
 * finished reading by the time it returns; this one's rests on the last-reader rule above. Sharing one
 * helper would mean one KDoc defending two unrelated claims, and a future refcounted receive path
 * (`retain()` on transfer instead of a move) changes only this one.
 *
 * ## Why it matters on exactly one target
 *
 * On the JVM, Android and Node an inbound payload comes from `BufferFactory.Default` and the collector
 * takes it. On **Kotlin/Native Linux** `socket-udp`'s receive factory is `BufferFactory.deterministic()`,
 * whose buffers are a raw `malloc` that must be explicitly closed — so there, every unreleased datagram
 * of a long-lived session is permanently lost. Apple is *not* affected despite the same factory name:
 * `deterministicBufferFactory` aliases the ARC-backed default there.
 */
internal fun ReadBuffer.releaseReceived() {
    freeIfNeeded()
}

/** Where the pair stands that is kept ready. */
internal sealed interface SecondEnd {
    data object None : SecondEnd

    class At(
        val address: IpAddress,
    ) : SecondEnd
}

/** On which addresses of this host a second way may be kept ready ([IceGatherer.keepSecondOn]). */
@InternalIceApi
public sealed interface SecondOn {
    @InternalIceApi
    public data object Any : SecondOn

    /** The default network is a VPN, or may be one: only its own [addresses]. */
    @InternalIceApi
    public class Only(
        public val addresses: Set<IpAddress>,
    ) : SecondOn
}

/** A pair that could be kept ready beside the one in use. */
internal class SecondChoice(
    val pair: CandidatePair,
    val standing: SecondStanding,
)

/** What a pair is worth as the one that is kept ready beside the one in use. */
internal enum class SecondStanding {
    /** It cannot be that. */
    Unfit,

    /** It does not answer, and the peer has answered at this address of ours before. A network may come back without a word of the system's. */
    WorkedBefore,

    /** Others had a head start. */
    NotAsked,

    Answers,
}

/** Which local ends of the current generation the agent still has a use for. */
@InternalIceApi
public sealed interface NeededEnds {
    /** It has not settled on a pair, so any of them may turn out to be the way. */
    @InternalIceApi
    public data object All : NeededEnds

    /** Those with one of these [bases]. */
    @InternalIceApi
    public class Only(
        public val bases: Set<TransportAddress>,
    ) : NeededEnds
}

/** Whether the pair in use is silent: it was asked again and again, and nothing has come over it ([IceMachine.silence]). */
@InternalIceApi
public sealed interface Silence {
    @InternalIceApi
    public data object None : Silence

    /** The first question without an answer went out at [time]. */
    @InternalIceApi
    public class Since(
        public val time: Nanos,
    ) : Silence
}

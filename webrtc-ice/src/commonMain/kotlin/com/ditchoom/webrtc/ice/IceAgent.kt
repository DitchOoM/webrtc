@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeText
import com.ditchoom.webrtc.ice.IceAttributes.asPriority
import com.ditchoom.webrtc.ice.IceAttributes.asTieBreaker
import com.ditchoom.webrtc.stun.EntropyRandom
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.StunRetransmitPolicy
import com.ditchoom.webrtc.stun.StunTransaction
import com.ditchoom.webrtc.stun.StunTransactionEvent
import com.ditchoom.webrtc.stun.StunTransactionOutput
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.asErrorCode
import com.ditchoom.webrtc.stun.asText
import com.ditchoom.webrtc.stun.toInstant
import com.ditchoom.webrtc.stun.toNanos
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Timing and buffer seams for an [IceAgent] (all RFC defaults). Injected so a test can compress or
 * stretch the schedule and assert observable state, never a wall-clock budget (directive #4).
 */
public class IceConfig
    @InternalIceApi
    constructor(
        /**
         * How often we propose to start a new connectivity check (Ta, RFC 8445 section 14.2). Both peers use the longer of the two
         * proposals, and one that proposes nothing means [UNSAID_TA].
         */
        public val ta: Duration = PROPOSED_TA,
        /**
         * Retransmission policy for each *connectivity* check (RFC 8489 §6.2.1, via [StunTransaction]).
         *
         * Consent checks deliberately do **not** use it: RFC 7675 §4.1 transmits each consent request once
         * and paces the next independently, rather than retransmitting one request into a backoff chain.
         */
        @InternalIceApi
        public val checkPolicy: StunRetransmitPolicy = StunRetransmitPolicy(),
        /**
         * The base period between consent checks on the selected pair (RFC 7675 §4.1). Each actual interval is
         * randomized to 0.8–1.2× this, so the RFC's own default of 5 s yields the 4–6 s spacing it specifies.
         *
         * §4.1 also says an implementation MUST NOT configure a period below 4 s. That is a *deployment*
         * bound, not one this core can enforce: it is a caller-injected seam precisely so a fixture can
         * compress the whole schedule and still assert observable state under virtual time (directive #4).
         * The production default is the RFC's.
         */
        public val consentInterval: Duration = 5.seconds,
        /** How long without a consent response before the pair is declared dead (RFC 7675 §4.1). */
        public val consentTimeout: Duration = 30.seconds,
        /**
         * How long an agent looks for its path once both sides have the other's credentials, whatever became of its checks meanwhile: the "PAC timer" of
         * RFC 8863. Section 4 there: "While the timer is still running, the ICE agent MUST NOT update a checklist state from Running to Failed, even if
         * there are no pairs left in the checklist to check." The connection is `Connecting` for as long, or `Restarting` where a restart is under way, and
         * is lost after it.
         *
         * It is 39.5 seconds: "The RECOMMENDED duration for the PAC timer is equal to the agent's connectivity check transaction timeout, including all
         * retransmissions. When using default values for retransmission timeout (RTO) and Rc, this amounts to 39.5 seconds". "As usual, the application is
         * in the best position to determine what is reasonable for its scenario", and one on a phone does well not to take less.
         *
         * A pair that has answered may carry data for [consentTimeout], and has that long for its nomination, or this time again where that is shorter. So
         * there is always an end, also with a peer that never nominates. Close ends it at once, and so does a host without any address.
         */
        public val establishmentTimeout: Duration = PATIENCE,
        public val bufferFactory: BufferFactory = networkBuffer(),
        /**
         * How many pairs of an address of ours and one of the peer's an agent looks at, in all: 100, as RFC 8445 section 6.1.2.5 recommends. A peer that names
         * many addresses, whoever they belong to, has no more of them asked. Of more pairs those stay that give each address a turn, and among equals the best.
         * An application whose hosts have a dozen networks each, any two of which may be the pair that works, sets the product of both.
         */
        public val mostPairs: Int = MOST_PAIRS,
    ) {
        init {
            require(mostPairs >= 1) { "an agent cannot look for a path among $mostPairs pairs" }
        }

        /** What an application may set. Each option is explained at its property. */
        public class Builder
            @InternalIceApi
            constructor() {
                private val default = IceConfig()
                public var consentInterval: Duration = default.consentInterval
                public var consentTimeout: Duration = default.consentTimeout
                public var establishmentTimeout: Duration = default.establishmentTimeout

                /** @see IceConfig.mostPairs */
                public var mostPairs: Int = default.mostPairs

                @InternalIceApi
                public fun build(bufferFactory: BufferFactory): IceConfig =
                    IceConfig(
                        consentInterval = consentInterval,
                        consentTimeout = consentTimeout,
                        establishmentTimeout = establishmentTimeout,
                        bufferFactory = bufferFactory,
                        mostPairs = mostPairs,
                    )
            }

        @InternalIceApi
        public companion object {
            /** The interval of a peer whose description has no `a=ice-pacing` (RFC 8839 section 5.5). */
            public val UNSAID_TA: Duration = 50.milliseconds

            /** What we propose. */
            public val PROPOSED_TA: Duration = 20.milliseconds

            /** What RFC 8863 section 4 recommends: as long as a check with the RFC's retransmissions lasts. */
            public val PATIENCE: Duration = StunRetransmitPolicy().timeout

            /** The longest time without a check or a question to a STUN server while nothing answers: a network that is back is found in that time. */
            internal val LONGEST_GAP: Duration = 4.seconds

            /** What RFC 8445 section 6.1.2.5 recommends. */
            public const val MOST_PAIRS: Int = 100
        }
    }

/**
 * How many candidates that came before their description (RFC 8838 section 3.1) are kept before the oldest is dropped. A browser trickles
 * on the order of ten per generation, so this holds a whole one more than twice, and a peer that never sends the description costs a small
 * fixed amount of memory.
 */
@InternalIceApi
public const val MAX_HELD_CANDIDATES: Int = 32

/**
 * The **sans-io ICE agent** (RFC 8445 + trickle 8838 + consent 7675) — a pure
 * `handle(event, now): List<Output>` plus [nextDeadline], with **no dispatcher, clock, RNG, or socket
 * inside** (ARCHITECTURE §5.1). It owns the checklist, the connectivity-check state machine (driven by the
 * [StunTransaction] for retransmission), regular nomination, RFC 7675 consent, role-conflict
 * resolution, and ICE restart. The driver ([IceEvent.DatagramReceived] in, [IceOutput.Transmit] out)
 * owns all I/O; the same machine therefore establishes a full session under `runTest` virtual time on
 * every platform, and a 90-second field saga replays in milliseconds.
 *
 * **Generations.** All checklist state lives in one [Generation] object, and an ICE restart (RFC 8445
 * §9) *swaps* it rather than clearing fields. It does so in two steps. [IceEvent.Restart] only **proposes** a
 * generation beside the current one, which goes on unchanged, so [IceEvent.RollbackRestart] has nothing to
 * restore. The peer's answer ([IceEvent.SetRemoteCredentials]) puts it in place, and the outgoing one is
 * **retained** — credentials, checklist, nominated pair — until the new one nominates: data continues on
 * the old pair ([IcePath.Restarting]), and the peer's checks against the old credentials are still answered
 * so its consent (RFC 7675) does not expire mid-restart.
 *
 * **Trickle generations.** A trickled candidate may name the generation it was gathered in (RFC 8838
 * §3.1, [CandidateGeneration]), and if it does it is routed to that generation rather than to whichever
 * one happens to be current: applied, discarded as superseded, or **held** — bounded — until the
 * generation it names is signaled. That last case is the restart window, closed: a candidate for the
 * peer's new generation that overtakes the offer announcing it used to be naturalized into the outgoing
 * generation and discarded with it, leaving peer-reflexive learning (§7.3.1.3) to rediscover the path.
 * An **untagged** candidate — every peer that carries no ufrag, which is most of them — is applied to
 * the current generation exactly as it always was.
 *
 * The tie-breaker, the credentials and every transaction id come from the platform's cryptographic source ([EntropyRandom]). Only
 * this module's tests can put a seeded one in its place, so that a scenario replays bit for bit.
 *
 * @param limit shared by all agents of a program that check at the same time.
 * @param jitter of the time between checks.
 */
@InternalIceApi
public class IceAgent internal constructor(
    initialRole: IceRole,
    private val random: Random,
    internal val config: IceConfig = IceConfig(),
    first: IceGeneration = IceGeneration.random(random),
    private val limit: CheckLimit = CheckLimit(),
    private val jitter: Jitter = Jitter(random::nextDouble),
) {
    /** [first] is the generation the session begins with, when a description has announced it already. */
    public constructor(
        initialRole: IceRole,
        config: IceConfig = IceConfig(),
        first: IceGeneration = IceGeneration.fresh(),
        limit: CheckLimit = CheckLimit(),
        jitter: Jitter = Jitter.fresh(),
    ) : this(initialRole, EntropyRandom(), config, first, limit, jitter)

    private var current: Generation = newGeneration(initialRole, first)
    private var proposal: Proposal = Proposal.None
    private var retained: RetainedGeneration = RetainedGeneration.None

    private val atOnce = AtOnce(config.ta)

    private val left = ArrayList<Left>()

    private val newRelayPairs = ArrayList<CandidatePair>()

    /**
     * The pairs over a relay of ours formed since the last call. The relay lets the peer in from the moment it has a permission for it, and
     * the peer's first check may come before ours goes out.
     */
    internal fun takeNewRelayPairs(): List<CandidatePair> {
        if (newRelayPairs.isEmpty()) return emptyList()
        return newRelayPairs.toList().also { newRelayPairs.clear() }
    }

    // ---- the PEER's generation timeline (RFC 8838 §3.1) ---------------------------------------------
    //
    // Deliberately NOT fields on [Generation]: these track the remote agent's generations, which advance
    // when the peer signals new credentials, not when we restart. A restart swaps `current` for a
    // generation that has been signaled nothing, and a ledger living inside it would forget — at exactly
    // the moment a late candidate for the peer's outgoing generation is most likely to arrive — which
    // remote ufrag we were ever talking to.
    private var remoteGeneration: RemoteGeneration = RemoteGeneration.None
    private val retiredRemoteUfrags = LinkedHashSet<Ufrag>()
    private val heldCandidates = mutableListOf<HeldCandidate>()

    // What the driver has last been told. Kept apart from the generation's own fields so a restart
    // (which installs a fresh generation already sitting at New) still emits the transition, and a
    // rollback (which reinstalls an old generation) re-publishes whatever that generation was at.
    private var publishedState: IceConnectionState = IceConnectionState.New
    private var publishedPath: IcePath = IcePath.Unnominated

    /** This agent's role. It may flip once on a role conflict (RFC 8445 §7.3.1.1), but an ICE restart
     *  never redetermines it (§9 → §6.1.1) — the new generation inherits it by construction. */
    public val role: IceRole get() = current.role

    /** The credentials of the newest generation: the proposed one, or the current one. */
    public val localCredentials: IceCredentials get() = newest.localCredentials

    /** A generation from this agent's own random source. */
    internal fun drawGeneration(): IceGeneration = IceGeneration.random(random)

    internal val hasProposal: Boolean get() = proposal != Proposal.None

    private val newest: Generation
        get() =
            when (val p = proposal) {
                Proposal.None -> current
                is Proposal.Made -> p.generation
            }

    /** Of the pair that carries the data. */
    public val roundTrip: RoundTrip get() = (inUse?.entry ?: beforeNomination())?.roundTrip ?: RoundTrip.NotMeasured

    /**
     * The nominated pair the data goes over, with the clock of its consent: the current generation's, and until that has one the pair a restart is to
     * replace. Null when there is none. Read for every datagram.
     */
    private val inUse: Selection.Nominated?
        get() = current.selection as? Selection.Nominated ?: (retained as? RetainedGeneration.Retained)?.pair

    /**
     * Where data goes now. Before a pair is nominated that is the first one that has answered a check of ours: "An ICE agent MAY send data on any
     * valid pair before selected pairs have been produced" (RFC 8445 section 12.1). It stays that one until it fails, has answered nothing for
     * [IceConfig.consentTimeout] (RFC 7675 section 5.1), or a pair is nominated. The connection state and [IcePath] do not speak of it.
     */
    internal fun carrier(): DataCarrier {
        val path = pathNow().carrier
        return if (path == DataCarrier.None) beforeNomination()?.let { DataCarrier.Riding(it.pair) } ?: DataCarrier.None else path
    }

    /** The addresses of ours at which the peer has answered, in whatever generation. */
    private val worked = LinkedHashSet<IpAddress>()

    private fun worksAt(address: IpAddress) {
        if (worked.add(address) && worked.size > MAX_WORKED) worked -= worked.first()
    }

    /** Told each time the peer has shown where it is, first the end of ours it was heard at. */
    internal var shown: (TransportAddress, TransportAddress, ShownBy) -> Unit = { _, _, _ -> }

    /** Whether the pair in use is one of the generation of [ufrag]. */
    internal fun isInUse(ufrag: Ufrag): Boolean = inUse?.of?.localCredentials?.ufrag == ufrag

    /** Whether the peer may still send to an end of a generation the data has left ([Left]). */
    internal fun mayBeSentTo(end: TransportAddress): Boolean = left.any { l -> l.generation.localCandidates.any { it.base == end } }

    /** Whether it is of interest that the peer sends data over the pair in use ([onPeerFollowed]). Read for every datagram. */
    internal val awaitsPeer: Boolean get() = left.isNotEmpty()

    /** Data has come over the pair in use, so the peer has gone over to it. */
    internal fun onPeerFollowed(now: Instant) {
        for (l in left) l.until = minOf(l.until, now + IN_FLIGHT)
    }

    private fun beforeNomination(): PairEntry? {
        val generation = current
        if (generation.selection != Selection.None || generation.state is IceConnectionState.Failed) return null
        return (generation.first as? FirstPair.On)?.entry
    }

    /** The connection state (RFC 8445 §6.1.2.6): the current generation's, and [IceConnectionState.New] while a restart is proposed. */
    public val state: IceConnectionState get() = stateNow()

    /** The current generation's state, whether a restart is proposed or not. */
    internal val currentState: IceConnectionState get() = current.state

    /** Where application traffic rides right now (RFC 8445 §9 — see [IcePath]). */
    public val path: IcePath get() = pathNow()

    /**
     * Whether one of [interfaces] is left of what this agent stands on: the pair in use, or, before one is nominated and while a restart is in
     * flight, any end of the newest generation. One that is still being gathered stands on what it will find. Compares addresses without their
     * ports, and by the local socket ([localSocket]), which for a relay is the end that faces its server.
     */
    public fun standsOn(interfaces: List<LocalInterface>): Boolean {
        fun IceCandidate.isLeft() = interfaces.any { it.address.ip == localSocket.ip }
        val newest = (proposal as? Proposal.Made)?.generation ?: current
        newest.selected?.let { return it.pair.local.isLeft() }
        return if (newest.localCandidates.isEmpty()) newest.supply == LocalSupply.Open else newest.localCandidates.any { it.isLeft() }
    }

    /** Whether a pair of the current generation has been nominated, whatever became of it. */
    internal val isCurrentNominated: Boolean get() = current.selection != Selection.None

    /** Whether the newest generation still looks for its pair. */
    public val isSearching: Boolean get() = newest.selected == null

    /** Whether the newest generation is still on its way to the addresses it is to move the data to ([IceEvent.Prefer]). */
    public val isOnItsWay: Boolean get() = isSearching && newest.start.let { it is HeadStart.Promised || it is HeadStart.Running }

    /**
     * The earliest instant the driver must call `handle(TimerFired)` — the min of the pacing tick, every
     * in-flight check's retransmit deadline, and the consent refresh/expiry. Null means no timer armed.
     *
     * Of a retained generation only the consent of its pair is clocked: that carries data, which needs consent (RFC 7675 section 5.1). It runs no
     * other checks.
     */
    public fun nextDeadline(now: Instant): Instant? {
        // Revocation is terminal, so it short-circuits before anything else is even considered — a late
        // trickled candidate must not re-arm pacing on a dead generation, and a deadline left armed on a
        // generation whose `onTimer` does nothing is a driver that spins without advancing time. Written
        // as the first arm of the exhaustive `when` below rather than a guard above it, so adding a
        // Selection case is a compile error here instead of a silently-skipped clock.
        var earliest: Instant? = null

        fun consider(instant: Instant?) {
            if (instant != null && (earliest == null || instant < earliest!!)) earliest = instant
        }
        when (val selection = current.selection) {
            is Selection.Revoked -> return left.minOfOrNull { it.until }
            Selection.None -> {
                // The liveness backstop keeps a deadline armed even when nothing else is (a wedged
                // nomination, a peer that never nominates, or an empty checklist), so the driver always
                // reaches a terminal.
                if (current.state !is IceConnectionState.Failed) consider(current.establishmentDeadline)
                if (current.nextToNominate(now) != null) consider(current.nominationOverdueAt())
                for (entry in current.checklist) consider((entry.nomination as? OurNomination.PutOff)?.until?.takeIf { it > now })
                ((current.first as? FirstPair.On)?.entry?.answered as? Answered.Yes)?.let { consider(it.at + config.consentTimeout) }
            }
            is Selection.Nominated -> consider((selection.consent.doubt as? Doubt.Until)?.time)
            is Selection.EndGone -> Unit
        }
        inUse?.consent?.let {
            // Consent has two independent deadlines and neither gates the other (RFC 7675 §4.1): the
            // next check goes out on its own cadence whether or not an earlier one is still
            // unanswered, and revocation is measured from the last *response*. Gating the cadence on
            // an in-flight check — which is what modelling consent as a retransmitting transaction
            // forced — is what let one backoff chain span the whole window and leave it undefended.
            consider(it.nextCheckAt)
            consider(it.lastResponseAt + config.consentTimeout)
            consider(it.questions.nextAt())
            if (inUse?.of === current &&
                replacement(now) != null
            ) {
                it.questions.silentAt(answerDue).fold({}) { at -> consider(at.toInstant()) }
            }
        }
        (current.second as? Second.Kept)?.let { if (it.entry.state !is CheckState.InProgress) consider(it.askAt) }
        for (generation in left) consider(generation.until)
        ((current.start as? HeadStart.Running)?.until)?.let { consider(it) }
        if (current.remote is RemotePeer.Signaled && current.hasWaiting()) {
            consider(current.nextPacingAt)
        }
        for (entry in current.checklist) {
            consider((entry.state as? CheckState.Resting)?.until)
            val check = (entry.state as? CheckState.InProgress)?.check ?: continue
            consider(check.transaction.nextDeadline())
            consider((check.refusal as? SendRefusal.AgainAt)?.time)
        }
        return earliest
    }

    public fun handle(
        event: IceEvent,
        now: Instant,
    ): List<IceOutput> {
        val out = mutableListOf<IceOutput>()
        when (event) {
            is IceEvent.AddLocalCandidate -> onAddLocalCandidate(event, now, out)
            is IceEvent.AddRemoteCandidate -> onTrickledCandidate(event, now, out)
            is IceEvent.SetRemoteCredentials -> onSetRemoteCredentials(event, now, out)
            is IceEvent.DatagramReceived -> onDatagram(event, now, out)
            IceEvent.TimerFired -> onTimer(now, out)
            IceEvent.PathHint -> onPathHint(now, out)
            is IceEvent.Sign -> onSign(event.of, now, out)
            is IceEvent.CheckNotPermitted -> onCheckNotPermitted(event, now)
            is IceEvent.LocalEndsFreed -> onLocalEndsFreed(event.kept, now, out)
            is IceEvent.LocalEndLost -> onLocalEndLost(event.base, now, out)
            is IceEvent.Prefer -> onPrefer(event, now)
            is IceEvent.NoLocalEnds -> onNoLocalEnds(event.generation, now, out)
            is IceEvent.Restart -> onRestart(event.generation, out)
            IceEvent.RollbackRestart -> onRollbackRestart(out)
        }
        return out
    }

    /** The generation of ours that [tag] names, or null when it is gone. */
    private fun ours(tag: CandidateGeneration): Generation? =
        when (tag) {
            CandidateGeneration.Untagged -> newest
            is CandidateGeneration.Tagged -> listOf(newest, current).firstOrNull { it.localCredentials.ufrag == tag.ufrag }
        }

    private fun onPrefer(
        event: IceEvent.Prefer,
        now: Instant,
    ) {
        val generation = ours(event.generation) ?: return
        if (generation.selection != Selection.None) return
        generation.start = HeadStart.Promised(event.addresses)
        if (generation === current) beginHeadStart(now)
    }

    /** It lasts until a check of the preferred addresses has had the time for two repetitions. The pair a restart is to replace carries the data meanwhile. */
    private fun beginHeadStart(now: Instant) {
        val promised = current.start as? HeadStart.Promised ?: return
        current.start = HeadStart.Running(promised.addresses, now + nominationPatience)
    }

    private fun endHeadStart(now: Instant) {
        val running = current.start as? HeadStart.Running ?: return
        if (now < running.until) return
        current.start = HeadStart.None
        if (current.checklist.any { it.state == CheckState.Waiting }) armPacing(now)
    }

    private fun onNoLocalEnds(
        tag: CandidateGeneration,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        when (val generation = ours(tag)) {
            null -> Unit
            current -> endWithoutLocalEnds(now, out)
            else -> {
                generation.localCandidates.clear()
                generation.supply = LocalSupply.Ended
                publishState(out)
            }
        }
    }

    private fun endWithoutLocalEnds(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        if (generation.selection !is Selection.None || generation.state is IceConnectionState.Failed) return
        generation.localCandidates.clear()
        for (entry in generation.checklist) clearTransaction(entry, becomes = CheckState.Failed)
        generation.checklist.clear()
        findFirstPairAgain(now)
        if (retained is RetainedGeneration.Retained) {
            if (generation.establishmentDeadline == null) generation.establishmentDeadline = now + config.establishmentTimeout
        } else {
            generation.establishmentDeadline = null
            transition(IceConnectionState.Failed(IceFailureReason.NoLocalCandidates), out)
        }
    }

    /**
     * What is left to do with the ends of the current generation (RFC 8445 section 8.3). It has settled when the selected pair has answered a
     * consent check [SETTLING] after it was selected. Then only that pair's end is needed, and that of every other pair that was ever nominated:
     * while both agents may still go over to it, it has to answer.
     */
    public fun neededEnds(): NeededEnds {
        val nominated = current.selection as? Selection.Nominated ?: return NeededEnds.All
        if (!nominated.consent.settled) return NeededEnds.All
        val second = (current.second as? Second.Kept)?.entry
        if (current.second.isOnTrial) return NeededEnds.All // another one may have to take its place
        val mayStillBeUsed = current.checklist.filter { (it.nominatedByPeer || it.nominatedByUs) && it.state != CheckState.Failed }
        return NeededEnds.Only((mayStillBeUsed + listOfNotNull(nominated.entry, second)).mapTo(HashSet()) { it.pair.local.base })
    }

    // ---- the second pair ----------------------------------------------------------------------------

    /** Whether it is time to choose a pair to keep ready: the search has settled, none is kept, and there may be one. Read for every flush, and costs nothing. */
    internal fun lacksSecond(now: Instant): Boolean {
        val used = current.selection as? Selection.Nominated ?: return false
        if (!used.consent.settled || current.second != Second.None) return false
        for (i in current.checklist.indices) if (current.checklist[i].standing(used.entry, now) != SecondStanding.Unfit) return true
        return false
    }

    /** The pairs that could be kept ready, all on another end than the one in use. */
    internal fun mayBeSecond(now: Instant): List<SecondChoice> {
        val used = current.selected ?: return emptyList()
        return current.checklist.map { SecondChoice(it.pair, it.standing(used, now)) }.filter { it.standing != SecondStanding.Unfit }
    }

    private fun PairEntry.standing(
        used: PairEntry,
        now: Instant,
    ): SecondStanding =
        when {
            pair.local.base == used.pair.local.base -> SecondStanding.Unfit
            hasConsent(now) -> SecondStanding.Answers
            asSecond == AsSecond.NotTried && current.holdsBack(pair.local) -> SecondStanding.NotAsked
            pair.local.localSocket.ip in worked -> SecondStanding.WorkedBefore
            else -> SecondStanding.Unfit
        }

    /**
     * Keeps [pair], one of [mayBeSecond], ready: it is asked now and then every [SECOND_PAUSE] at most, until it does not answer any more. One that did not
     * is asked again each [RETRY_PAUSE] and with a few requests only, as long as there is no better one. Both agents may do this, each for a pair of its
     * own; the other one has nothing to do for it but answer.
     */
    internal fun keepSecond(
        pair: CandidatePair,
        now: Instant,
    ) {
        val entry = current.checklist.firstOrNull { it.pair == pair } ?: return
        val standing = entry.standing(current.selected ?: return, now)
        entry.asSecond = AsSecond.Tried
        current.second =
            if (standing == SecondStanding.WorkedBefore) {
                Second.Kept(entry, now + pauseOf(RETRY_PAUSE), Trial.Again)
            } else {
                Second.Kept(entry, now, Trial.First)
            }
    }

    /** The pair that was kept ready is not any more: its end can be closed. */
    internal fun dropSecond() {
        current.second = Second.None
    }

    /** Our end of the pair that is kept ready. */
    internal val secondEnd: SecondEnd
        get() = (current.second as? Second.Kept)?.let { SecondEnd.At(it.entry.pair.local.localSocket.ip) } ?: SecondEnd.None

    private fun askSecond(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val second = current.second as? Second.Kept ?: return
        if (current.selection !is Selection.Nominated || second.entry.state is CheckState.InProgress || now < second.askAt) return
        second.askAt = now + pauseOf(SECOND_PAUSE)
        startCheck(second.entry, CheckPurpose.Connectivity, now, out)
    }

    private fun pauseOf(most: Duration): Duration = most * (LEAST_OF_PAUSE + (1 - LEAST_OF_PAUSE) * jitter.next())

    /** Whether [entry] is kept ready: by us, or by the peer, which has asked on it not long ago. */
    private fun Generation.isKept(
        entry: PairEntry,
        now: Instant,
    ): Boolean =
        (second as? Second.Kept)?.entry === entry || (entry.asked as? Asked.At)?.let { now < it.time + config.consentTimeout } == true

    /** Whether data may be sent over [entry] now, which besides needs consent that is not over. Where the peer does the asking ours is, and one answer renews it. */
    private fun Generation.isReady(
        entry: PairEntry,
        now: Instant,
    ): Boolean = entry.hasConsent(now) && (isAgreed(entry) || isKept(entry, now))

    /** The best pair that has answered since the one in use was asked for the first time in this silence. */
    private fun replacement(now: Instant): PairEntry? {
        val generation = current
        val used = generation.selection as? Selection.Nominated ?: return null
        val since = used.consent.questions.silentSince() ?: return null
        return generation.checklist
            .filter {
                it !== used.entry &&
                    generation.isReady(it, now) &&
                    ((it.answered as? Answered.Yes)?.at ?: Instant.DISTANT_PAST) >= since
            }.maxWithOrNull(bestLast(generation.role))
    }

    /**
     * The pair in use has not answered for [LATE]: those that are kept ready are asked whether they answer, each once and with the pace of all other checks,
     * because the peer may keep many. One lost answer is no reason yet, for the peer would see in it one to doubt its own pair. When the pair in use counts as
     * silent the data goes over to the best that has answered.
     */
    private fun leaveForSecond(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        val used = generation.selection as? Selection.Nominated ?: return
        val since = used.consent.questions.silentSince() ?: return
        if (now < since + LATE) return
        for (entry in generation.checklist.toList()) {
            if (entry === used.entry || entry.state != CheckState.Succeeded || !generation.isKept(entry, now)) continue
            if ((entry.answered as Answered.Yes).at >= since) continue
            entry.state = CheckState.Waiting
            armPacing(now)
        }
        if (!used.consent.questions
                .silentAt(used.entry.answerDue)
                .isBy(now.toNanos())
        ) {
            return
        }
        val next = replacement(now) ?: return
        used.entry.nominatedByPeer = false
        used.entry.nominatedByUs = false
        takeOver(next, now, out)
    }

    /**
     * The system says that the address under the pair in use is gone. That is a hint: its socket stays open and the peer may still send there. But a pair that is
     * ready on one of [interfaces] is better now.
     */
    internal fun leaveGoneAddress(
        interfaces: List<LocalInterface>,
        now: Instant,
    ): List<IceOutput> {
        val out = mutableListOf<IceOutput>()
        val generation = current
        val used = generation.selection as? Selection.Nominated ?: return out

        fun PairEntry.isOnHost() = interfaces.any { it.address.ip == pair.local.localSocket.ip }
        if (used.entry.isOnHost()) return out
        generation.checklist
            .filter { it !== used.entry && it.isOnHost() && generation.isReady(it, now) }
            .maxWithOrNull(bestLast(generation.role))
            ?.let { takeOver(it, now, out) }
        return out
    }

    /** How often the data went over to a pair that the peer had not agreed on: it follows by our check, and one that does not needs a restart. */
    internal var takeOvers: Int = 0
        private set

    /**
     * The data goes over [entry] although nobody may have nominated it. Section 8.1.1 of RFC 8445 has the controlling agent nominate once, and section 12.1 has
     * data go over the nominated pair only. With that pair dead nothing is gained by keeping to it. libwebrtc nominates again and again in the same way.
     */
    private fun takeOver(
        entry: PairEntry,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        if (!generation.isAgreed(entry)) takeOvers++
        use(entry, now, out)
        askAgreed(entry, now, out)
    }

    /** The peer checks [entry]. What comes before we have settled on a pair is the search, and says nothing of what the peer keeps ready. */
    private fun askedBy(
        entry: PairEntry,
        now: Instant,
    ) {
        if ((current.selection as? Selection.Nominated)?.consent?.settled == true) entry.asked = Asked.At(now)
    }

    /**
     * Data of the peer's comes over the pair of [localBase] and [source], which is not the one in use. It has gone over to that one, so the pair in use is
     * asked whether it still answers, and left for the peer's if not ([leaveSilentPair]). A check alone says less: it asks the pairs it keeps ready as well.
     */
    internal fun onPeerCarries(
        localBase: TransportAddress,
        source: TransportAddress,
        now: Instant,
    ): List<IceOutput> {
        val out = mutableListOf<IceOutput>()
        val used = current.selection as? Selection.Nominated ?: return out
        if (!used.consent.settled || used.consent.doubt != Doubt.None) return out
        val entry = current.checklist.firstOrNull { it.pair.local.base == localBase && it.pair.remote.address == source } ?: return out
        if (entry === used.entry || entry.asked == Asked.Never) return out
        used.ask(now)
        driveQuestions(used, now, out)
        if (entry.state == CheckState.Succeeded) startCheck(entry, CheckPurpose.Connectivity, now, out)
        return out
    }

    private fun onLocalEndsFreed(
        kept: Set<TransportAddress>,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        dropEnds { it !in kept }
        findFirstPairAgain(now)
        maybeComplete(out)
    }

    /** The candidates of the current generation on the bases that are [gone], and their pairs. */
    private fun dropEnds(gone: (TransportAddress) -> Boolean) {
        val generation = current
        generation.localCandidates.removeAll { gone(it.base) }
        for (entry in generation.checklist.toList()) {
            if (!gone(entry.pair.local.base)) continue
            clearTransaction(entry, becomes = CheckState.Failed)
            generation.checklist.remove(entry)
            if ((generation.second as? Second.Kept)?.entry === entry) generation.second = Second.None
        }
    }

    private fun onLocalEndLost(
        base: TransportAddress,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val used = inUse
        val others = listOfNotNull((proposal as? Proposal.Made)?.generation, (retained as? RetainedGeneration.Retained)?.generation)
        for (generation in others + left.map { it.generation }) generation.localCandidates.removeAll { it.base == base }
        dropEnds { it == base }
        when {
            used == null -> Unit
            used.entry.pair.local.base != base -> onPathHint(now, out)
            used.of === current -> leaveLostEnd(used, now, out)
            else -> {
                retained = RetainedGeneration.None // the restart goes on, and only it can bring a pair now
                publishPath(out)
                if (current.supply == LocalSupply.Ended) endWithoutLocalEnds(now, out)
            }
        }
        findFirstPairAgain(now)
        nominate(now, out)
        maybeComplete(out)
    }

    /**
     * The end under the pair in use is gone. A pair both sides have agreed on takes its place at once, and the peer is told by a check on it. Any
     * other needs a restart: a second nomination is not allowed (RFC 8445 section 8.1.1), nor is data on a pair that is not selected (section
     * 12.1), and a peer that keeps to that would go on sending to the end that is gone.
     *
     * Consent on an agreed pair may be too old for data (RFC 7675 section 5.1). Then there is no path until it has answered.
     */
    private fun leaveLostEnd(
        used: Selection.Nominated,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        generation.selection = Selection.EndGone(used.entry)
        val agreed = generation.checklist.filter { generation.isAgreed(it) }
        val next = agreed.filter { it.hasConsent(now) }.maxWithOrNull(bestLast(generation.role))
        if (next == null) {
            val ready = generation.checklist.filter { generation.isReady(it, now) }.maxWithOrNull(bestLast(generation.role))
            if (ready != null) return takeOver(ready, now, out)
        }
        if (next != null) {
            use(next, now, out)
            askAgreed(next, now, out)
            return
        }
        transition(IceConnectionState.Failed(IceFailureReason.LocalEndLost(used.entry.pair.local.base)), out)
        publishPath(out)
        for (entry in agreed) askAgreed(entry, now, out)
    }

    /** Whether both sides may use [entry], as far as we know: one nominated it, and it has answered. */
    private fun Generation.isAgreed(entry: PairEntry): Boolean =
        entry.state == CheckState.Succeeded && if (role == IceRole.Controlled) entry.nominatedByPeer else entry.nominatedByUs

    /** Asks a pair that [isAgreed] once more, by the check that made it so: if we chose it, with our nomination of it. */
    private fun askAgreed(
        entry: PairEntry,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val purpose = if (current.role == IceRole.Controlling) CheckPurpose.Nomination else CheckPurpose.Connectivity
        startCheck(entry, purpose, now, out)
    }

    private fun PairEntry.hasConsent(now: Instant): Boolean =
        (answered as? Answered.Yes)?.let { now < it.at + config.consentTimeout } == true

    private fun onCheckNotPermitted(
        event: IceEvent.CheckNotPermitted,
        now: Instant,
    ) {
        val peer = current.remote as? RemotePeer.Signaled ?: return
        val entry = current.checklist.firstOrNull { it.pair.local.base == event.localBase && it.pair.remote.address == event.remote }
        val check = (entry?.state as? CheckState.InProgress)?.check ?: return
        if (check.refusal == SendRefusal.None) check.refusal = SendRefusal.AgainAt(now + peer.ta)
    }

    /**
     * A hint only has the pair in use asked ([Questions]); there is nothing to revoke or fail here. Consent checks keep their distance: the
     * period between them must not be less than four seconds (RFC 7675 section 5.1).
     */
    private fun onPathHint(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val nominated = inUse ?: return
        nominated.consent.questions.doubt(now)
        driveQuestions(nominated, now, out)
    }

    private fun onSign(
        sign: PathSign,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val nominated = inUse ?: return
        val questions = nominated.consent.questions
        when (sign) {
            PathSign.NetworkMoved -> questions.sign(now)
            PathSign.NetworkBetter, PathSign.SendWorks -> if (awaitsAnswer) questions.sign(now)
            PathSign.PeerHeard -> questions.peerHeard(now)
            PathSign.DataUnanswered -> questions.doubt(now)
            PathSign.AppSends -> questions.appSends(now)
        }
        driveQuestions(nominated, now, out)
        leaveForSecond(now, out)
    }

    private fun driveQuestions(
        nominated: Selection.Nominated,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val questions = nominated.consent.questions
        if (!questions.isDue(now)) return
        val remote = nominated.of.signaledCredentials ?: return
        val entry = nominated.entry
        val id = transactionId(random)
        questions.ask(id, now)
        out += transmit(entry.pair.local.base, entry.pair.remote.address, bindingRequest(nominated.of, entry, id, nominate = false, remote))
    }

    /**
     * Whether the peer is at [address]: a check that carries our password came from there, or an answer with its own. That a description names
     * it says nothing about who is there. In this generation, in a proposed one or in the one a restart keeps alive.
     */
    internal fun isPeerAddress(address: TransportAddress): Boolean =
        address in current.verified ||
            (proposal as? Proposal.Made)?.generation?.verified?.contains(address) == true ||
            (retained as? RetainedGeneration.Retained)?.generation?.verified?.contains(address) == true ||
            left.any { address in it.generation.verified }

    /** Whether the peer's signalling names [address], in any generation there is. */
    internal fun isSignaled(address: TransportAddress): Boolean =
        listOfNotNull(
            current,
            (proposal as? Proposal.Made)?.generation,
            (retained as? RetainedGeneration.Retained)?.generation,
        ).any { it.names(address) }

    // ---- candidate + credential intake --------------------------------------------------------------

    private fun onAddLocalCandidate(
        event: IceEvent.AddLocalCandidate,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = ours(event.generation) ?: return
        val candidate = event.candidate
        if (generation.localCandidates.any { it.address == candidate.address && it.type == candidate.type }) return
        generation.localCandidates += candidate
        generation.supply = LocalSupply.Open // it may have had none while the host was on no network
        if (generation === current) formPairs(now, out) else publishState(out) // a proposed one has no one to check yet
    }

    private fun onAddRemoteCandidate(
        candidate: IceCandidate,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val learned = current.remoteCandidates.indexOfFirst { it.address == candidate.address && it is IceCandidate.PeerReflexive }
        if (learned >= 0) return nameLearned(learned, candidate, out)
        if (current.isFull) {
            out += IceOutput.RemoteCandidateDiscarded(candidate, CandidateDiscardReason.TooMany)
            return
        }
        if (current.hear(candidate)) formPairs(now, out)
    }

    /**
     * The peer signals a candidate whose address its check has shown already (RFC 8838 section 11): the pairs with it take its type and
     * priority, and keep their state. Nothing is checked again and the path does not move; who asks what the pair is gets the right answer.
     */
    private fun nameLearned(
        index: Int,
        candidate: IceCandidate,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        val learned = generation.remoteCandidates[index]
        generation.remoteCandidates[index] = candidate
        for (entry in generation.checklist) {
            if (entry.pair.remote == learned) entry.pair = CandidatePair(entry.pair.local, candidate)
        }
        sortChecklist()
        val chosen = generation.selected
        when (generation.state) {
            is IceConnectionState.Connected -> if (chosen != null) transition(IceConnectionState.Connected(chosen.pair), out)
            is IceConnectionState.Completed -> if (chosen != null) transition(IceConnectionState.Completed(chosen.pair), out)
            else -> Unit
        }
        publishPath(out)
    }

    private fun onSetRemoteCredentials(
        event: IceEvent.SetRemoteCredentials,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val credentials = event.credentials
        adoptProposal(now, out)
        val before = current.remote as? RemotePeer.Signaled
        // The interval belongs to the generation: only a restart may change it (RFC 8839 section 4.4.1.1.1).
        if (before?.credentials != credentials) current.remote = RemotePeer.Signaled(credentials, maxOf(config.ta, event.ta))
        if (before != null && before.credentials != credentials) checkAnew(out)
        val released = adoptRemoteGeneration(credentials.ufrag)
        formPairs(now, out)
        // Whatever was waiting for these credentials was waiting for exactly this (RFC 8838 §3.1), and
        // enters through the same door every other remote candidate does — including its dedup, its
        // pairing and its pacing. Released AFTER the credentials are installed, so the pairs it forms are
        // checkable immediately rather than sitting until the next intake happens to run formPairs again.
        for (candidate in released) onAddRemoteCandidate(candidate, now, out)
    }

    /**
     * The peer has other credentials now and we have not restarted: the checklist and what came of it were another agent's, and are
     * discarded (RFC 9429 section 5.10). Only the nominations of pairs that were never valid stay, because a check can overtake the
     * description it belongs to.
     */
    private fun checkAnew(out: MutableList<IceOutput>) {
        val generation = current
        for (entry in generation.checklist) {
            if (entry.state == CheckState.Succeeded) entry.nominatedByPeer = false
            clearTransaction(entry, becomes = CheckState.Waiting)
            entry.state = CheckState.Waiting
            entry.answered = Answered.NotYet
        }
        generation.first = FirstPair.None
        generation.selection = Selection.None
        generation.roleConflictResolved = false
        generation.nextPacingAt = null
        generation.establishmentDeadline = null
        generation.nominationHas = NominationHas.TheTimeOfTheSearch
        if (generation.checklist.isNotEmpty()) transition(IceConnectionState.Checking, out)
        publishPath(out)
    }

    // ---- trickle generations (RFC 8838 §3.1) --------------------------------------------------------

    /**
     * Route a trickled candidate to the generation it names, or hold it until that generation exists.
     *
     * The four answers are four cases, not a nullable ufrag plus flags, because each carries different
     * data and a different action — and because "unknown" and "absent" are the two that a `Ufrag?` would
     * have collapsed into one, which is the whole defect: an *untagged* candidate must be applied now,
     * while one tagged for a generation we have not applied must not be.
     */
    private fun onTrickledCandidate(
        event: IceEvent.AddRemoteCandidate,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        when (val route = routeOf(event.generation)) {
            // No generation was named. While a restart is proposed it may be the peer's current one or its answer's, so both get it.
            CandidateRoute.Untagged -> {
                (proposal as? Proposal.Made)?.generation?.hear(event.candidate)
                onAddRemoteCandidate(event.candidate, now, out)
            }
            CandidateRoute.AppliedGeneration -> onAddRemoteCandidate(event.candidate, now, out)
            is CandidateRoute.SupersededGeneration ->
                out += IceOutput.RemoteCandidateDiscarded(event.candidate, CandidateDiscardReason.SupersededGeneration(route.ufrag))
            is CandidateRoute.UnappliedGeneration -> hold(event.candidate, route.ufrag, out)
        }
    }

    private fun routeOf(generation: CandidateGeneration): CandidateRoute =
        when (generation) {
            CandidateGeneration.Untagged -> CandidateRoute.Untagged
            is CandidateGeneration.Tagged ->
                when (val known = remoteGeneration) {
                    // Nothing signaled yet, so nothing to compare against: this candidate names a
                    // generation we cannot yet place. Held, not dropped — see [adoptRemoteGeneration],
                    // where the first credentials to arrive release the lot.
                    RemoteGeneration.None -> CandidateRoute.UnappliedGeneration(generation.ufrag)
                    is RemoteGeneration.Applied ->
                        when {
                            known.ufrag == generation.ufrag -> CandidateRoute.AppliedGeneration
                            generation.ufrag in retiredRemoteUfrags -> CandidateRoute.SupersededGeneration(generation.ufrag)
                            else -> CandidateRoute.UnappliedGeneration(generation.ufrag)
                        }
                }
        }

    /**
     * Record that the peer's applied generation is now [ufrag], retiring the one it replaces, and return
     * the held candidates that belong to it.
     *
     * The **first** application is deliberately permissive: everything held is released, whatever it was
     * tagged with. Before it there is no generation for a candidate to be late for, so a tag we cannot
     * match means only that the peer's `ufrag` attribute disagrees with its own `a=ice-ufrag` — and
     * stranding a whole first negotiation over a disagreement about an optional attribute would turn an
     * interop annoyance into a dead session. Once a generation *has* been applied, routing is strict:
     * from then on an unmatched tag genuinely distinguishes past from future.
     *
     * There is deliberately no sweep here for held candidates whose generation has since been superseded,
     * because **a held candidate's generation can never be superseded**: the hold is emptied in full the
     * instant its generation is applied, and a candidate for a generation already applied *and* left is
     * discarded at the door rather than held. Eviction is therefore the only way a held candidate leaves
     * without being used, and eviction is bounded ([hold]). A sweep for a state that cannot occur would be
     * untestable code claiming to defend a buffer that is defended elsewhere.
     */
    private fun adoptRemoteGeneration(ufrag: Ufrag): List<IceCandidate> {
        when (val known = remoteGeneration) {
            RemoteGeneration.None -> {
                remoteGeneration = RemoteGeneration.Applied(ufrag)
                val all = heldCandidates.map { it.candidate }
                heldCandidates.clear()
                return all
            }
            is RemoteGeneration.Applied -> {
                if (known.ufrag == ufrag) return takeHeld(ufrag)
                retire(known.ufrag)
                remoteGeneration = RemoteGeneration.Applied(ufrag)
                return takeHeld(ufrag)
            }
        }
    }

    /** Remove and return everything held for [ufrag] (insertion order preserved). */
    private fun takeHeld(ufrag: Ufrag): List<IceCandidate> {
        val released = heldCandidates.filter { it.ufrag == ufrag }
        heldCandidates.removeAll(released)
        return released.map { it.candidate }
    }

    /** A generation the peer has left: remembered, bounded, most-recently-retired last. */
    private fun retire(ufrag: Ufrag) {
        retiredRemoteUfrags.remove(ufrag)
        retiredRemoteUfrags += ufrag
        while (retiredRemoteUfrags.size > MAX_RETIRED_REMOTE_GENERATIONS) {
            retiredRemoteUfrags.remove(retiredRemoteUfrags.first())
        }
    }

    /**
     * Hold a candidate for a generation that has not been applied yet, evicting the oldest held candidate
     * when the buffer is full.
     *
     * The bound ([MAX_HELD_CANDIDATES]) is the point: a peer that trickles candidates tagged with
     * generations it never signals — broken, or hostile — would otherwise grow this without limit, and an
     * unbounded buffer fed straight off the network is a denial of service, not a feature. Eviction is
     * oldest-first because the newest tag is the likeliest to be the one about to be signaled. Nothing
     * here is clocked: a held candidate is released by an *event* (the credentials arriving), never by a
     * timer, so this adds no deadline to [nextDeadline] and the core stays sans-io.
     */
    private fun hold(
        candidate: IceCandidate,
        ufrag: Ufrag,
        out: MutableList<IceOutput>,
    ) {
        while (heldCandidates.size >= MAX_HELD_CANDIDATES) {
            val evicted = heldCandidates.removeAt(0)
            out +=
                IceOutput.RemoteCandidateDiscarded(
                    evicted.candidate,
                    CandidateDiscardReason.UnappliedGenerationOverflow(CandidateGeneration.Tagged(evicted.ufrag)),
                )
        }
        heldCandidates += HeldCandidate(ufrag, candidate)
    }

    // Pair every compatible (local, remote); RFC 8445 §6.1.2.2/§6.1.2.4. Runs on each intake so trickled
    // candidates extend the checklist incrementally.
    private fun formPairs(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        if (generation.remote !is RemotePeer.Signaled) return
        val known = generation.checklist.mapTo(HashSet()) { it.pair.local to it.pair.remote }
        val added = ArrayList<PairEntry>()
        for (local in generation.localCandidates) {
            for (remote in generation.remoteCandidates) {
                if (!compatible(local, remote)) continue
                if (!known.add(local to remote)) continue
                val entry = PairEntry(CandidatePair(local, remote), CheckBudget(config.checkPolicy.rto))
                if (local.base to remote.address in generation.nominatedEarly) entry.nominatedByPeer = true
                generation.checklist += entry
                if (local is IceCandidate.Relayed) added += entry
            }
        }
        pruneRedundant()
        keepTheBest()
        for (entry in added) if (entry in generation.checklist) newRelayPairs += entry.pair
        sortChecklist()
        if (generation.checklist.isNotEmpty() && generation.nextPacingAt == null) generation.nextPacingAt = now
        // Arm the liveness backstop once we have credentials and something to try (even if pairing yields
        // an empty checklist — the "zero compatible candidates" case must still fail, not hang).
        if (generation.localCandidates.isNotEmpty() && generation.establishmentDeadline == null) {
            generation.establishmentDeadline = now + config.establishmentTimeout
        }
        if (generation.state is IceConnectionState.New && generation.checklist.isNotEmpty()) {
            transition(IceConnectionState.Checking, out)
        }
    }

    // A redundant pair (RFC 8445 §6.1.2.4): same base and same remote address — keep the highest priority.
    // Only *unstarted* pairs (Waiting/Frozen) are ever pruned; a pair that is checking, valid, failed, or
    // selected is kept regardless, so pruning can never delete an in-flight/selected pair or orphan its
    // transaction (a trickled higher-priority candidate must not evict a pair already doing work).
    private fun pruneRedundant() {
        val generation = current
        val keptKeys = HashSet<Pair<TransportAddress, TransportAddress>>()
        val kept = mutableListOf<PairEntry>()
        val unstarted = mutableListOf<PairEntry>()
        for (entry in generation.checklist) {
            val started = entry.state != CheckState.Waiting && entry.state != CheckState.Frozen
            if (entry === generation.selected || started) {
                kept += entry
                keptKeys += entry.pair.local.base to entry.pair.remote.address
            } else {
                unstarted += entry
            }
        }
        unstarted.sortByDescending { it.pair.priority(generation.role) }
        for (entry in unstarted) {
            if (keptKeys.add(entry.pair.local.base to entry.pair.remote.address)) kept += entry
        }
        generation.checklist.clear()
        generation.checklist += kept
    }

    /**
     * RFC 8445 section 6.1.2.5: no more than [IceConfig.mostPairs]. Which ones is decided as [Generation.nextToCheck] orders them, each address having its
     * turn before any has a second one, and by priority among equals: by priority alone the relays would go first, which are what always works, and then
     * whole networks of ours. Both agents come to the same pairs so. A pair that has answered is never among those that go, and one over which the
     * peer has reached us goes last.
     */
    private fun keepTheBest() {
        val generation = current
        val most = config.mostPairs
        if (generation.checklist.size <= most) return
        val (kept, spare) = generation.checklist.partition { it === generation.selected || it.answered != Answered.NotYet }
        val (reached, others) =
            spare.sortedByDescending { it.pair.priority(generation.role) }.partition {
                it.pair.local.base to it.pair.remote.address in generation.reachedBy
            }
        val stay = LinkedHashSet(kept)
        reached.take(maxOf(0, most - stay.size)).let { stay += it }
        val turns = Turns()
        for (entry in stay) turns.take(entry)
        val left = others.toMutableList()
        while (stay.size < most && left.isNotEmpty()) {
            val next = left.minBy { turns.of(it) } // the first of equals, and the list is by priority
            left -= next
            turns.take(next)
            stay += next
        }
        for (entry in generation.checklist) if (entry !in stay) clearTransaction(entry, becomes = CheckState.Failed)
        generation.checklist.retainAll(stay)
    }

    private fun sortChecklist() = current.checklist.sortByDescending { it.pair.priority(current.role) }

    // Ensure a pacing tick is scheduled — call whenever a pair (re)enters Waiting outside formPairs
    // (e.g. a 487 retry), so a checklist that had gone idle picks the pair back up.
    private fun armPacing(now: Instant) {
        if (current.nextPacingAt == null) current.nextPacingAt = now
    }

    private fun compatible(
        local: IceCandidate,
        remote: IceCandidate,
    ): Boolean = local.component == remote.component && local.transport == remote.transport && sameFamily(local.address, remote.address)

    // ---- the pacing / retransmit / consent tick -----------------------------------------------------

    private fun onTimer(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        endHeadStart(now)
        left.removeAll { it.until <= now }
        val generation = current
        // 0. RFC 7675 §5.1: a revoked generation is terminal. It retransmits nothing, paces nothing,
        // nominates nothing and refreshes nothing — recovery is an ICE restart, which installs a *new*
        // generation, never more work on this one. Paired with [nextDeadline] returning null, this leaves
        // the driver genuinely quiet rather than looping over a corpse.
        if (generation.consentRevoked) return
        // 1. Retransmit or fail every check whose transaction deadline has arrived.
        for (entry in generation.checklist.toList()) {
            val txn = entry.transaction ?: continue
            val deadline = txn.nextDeadline() ?: continue
            if (deadline <= now) driveTransaction(entry, txn.handle(StunTransactionEvent.TimerExpired, now), now, out)
        }
        for (entry in generation.checklist.toList()) {
            val check = (entry.state as? CheckState.InProgress)?.check ?: continue
            val again = check.refusal as? SendRefusal.AgainAt ?: continue
            if (again.time > now) continue
            check.refusal = SendRefusal.SentAgain
            sendAgain(entry, check, now, out)
        }
        for (entry in generation.checklist) {
            if ((entry.state as? CheckState.Resting)?.let { it.until <= now } != true) continue
            entry.state = CheckState.Waiting
            armPacing(now)
        }
        // 2. Pace one new ordinary check per Ta (RFC 8445 §6.1.4.2).
        val pacingAt = generation.nextPacingAt
        val peer = generation.remote
        if (peer is RemotePeer.Signaled && pacingAt != null && now >= pacingAt) startNextCheck(peer.ta, now, out)
        findFirstPairAgain(now)
        // 3. Nomination (controlling): the best valid pair, and the next one when that does not answer in time.
        nominate(now, out)
        // 4. Consent freshness on the selected pair (RFC 7675).
        driveConsent(now, out)
        askSecond(now, out)
        leaveForSecond(now, out)
        // 5. Liveness backstop: never hang — fail with a typed reason if unselected by the deadline.
        val backstop = generation.establishmentDeadline
        if (generation.selected == null && backstop != null && now >= backstop && generation.state !is IceConnectionState.Failed) {
            generation.endsItsSearch()
            val reason =
                when {
                    generation.localCandidates.isEmpty() -> IceFailureReason.NoLocalCandidates
                    generation.checklist.isEmpty() -> IceFailureReason.NoCandidatePairs
                    generation.workingPairs > 0 -> IceFailureReason.NoPairNominated(generation.workingPairs)
                    else -> IceFailureReason.AllPairsFailed(generation.checklist.size)
                }
            transition(IceConnectionState.Failed(reason), out)
        }
        maybeComplete(out)
    }

    private fun driveConsent(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val nominated = inUse ?: return
        val generation = nominated.of
        val consent = nominated.consent
        // `>=`, not `>`: nextDeadline arms exactly `lastResponseAt + consentTimeout`, so at that instant
        // the check must fire — a strict `>` would leave the deadline in the past and spin the driver.
        if (now - consent.lastResponseAt >= config.consentTimeout) {
            // Swapping the case *is* discarding the clock — the outstanding ids go with it, because
            // Selection.Revoked has nowhere to hold them. What still needs saying out loud is the
            // checklist: consent is revoked for these credentials, so no outstanding transaction can lead
            // anywhere, and one left armed would leave a deadline on a generation nothing will service.
            for (entry in generation.checklist) clearTransaction(entry, becomes = CheckState.Failed)
            generation.selection = Selection.Revoked(nominated.entry)
            if (generation === current) {
                transition(IceConnectionState.Failed(IceFailureReason.ConsentExpired), out)
            } else {
                retained = RetainedGeneration.None // the restart goes on, and only it can bring a pair now
            }
            publishPath(out) // the pair is dead: app data has nowhere to go, and must not keep flowing there
            return
        }
        val doubt = consent.doubt
        if (doubt is Doubt.Until && now >= doubt.time && leaveSilentPair(nominated, now, out)) return
        if (now >= consent.nextCheckAt) {
            sendConsentCheck(nominated, now, out)
            consent.nextCheckAt = now + nextConsentDelay()
            // After a sleep both are overdue, and one asks what both would.
            if (consent.questions.isDue(now)) consent.questions.asked(now)
            consent.questions.askedForConsent(now, nominated.entry.answerDue)
        }
        driveQuestions(nominated, now, out)
    }

    /**
     * The controlling agent's choice (RFC 8445 section 8.1.1): the best valid pair, with one nominating check at a time.
     *
     * A pair that answered its first check may fall silent before the check that nominates it, and that one takes 39.5 s to give up. So it
     * has [nominationPatience], and then the best of the other valid pairs is nominated beside it, one that shares neither address with a
     * silent one if there is any. The first to answer is used; when a better one answers after all, both agents go over to that
     * ([selectPair]).
     */
    private fun nominate(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        // `is None`, not "selected == null": a revoked generation also has no selected pair, and re-nominating some other Succeeded pair
        // of it would be under credentials RFC 7675 §5.1 has already retired.
        if (generation.role != IceRole.Controlling || generation.selection !is Selection.None) return
        val overdueAt = generation.nominationOverdueAt()
        if (overdueAt != null && now < overdueAt) return
        generation.nextToNominate(now)?.let { startCheck(it, CheckPurpose.Nomination, now, out) }
    }

    /** How long a nominating check may go unanswered before another pair is tried: until it goes out for the third time. */
    private val nominationPatience: Duration = config.checkPolicy.rto * 3

    /** When the last nominating check has had its time, or null when none is in flight. */
    private fun Generation.nominationOverdueAt(): Instant? =
        checklist
            .mapNotNull { (it.state as? CheckState.InProgress)?.check }
            .filter { it.purpose == CheckPurpose.Nomination }
            .maxOfOrNull { it.startedAt + nominationPatience }

    private fun Generation.nextToNominate(now: Instant): PairEntry? {
        if (role != IceRole.Controlling) return null
        val silent = checklist.filter { it.inFlightPurpose == CheckPurpose.Nomination }.map { it.pair }
        val apart =
            compareBy<PairEntry> { e ->
                silent.none {
                    it.local.base == e.pair.local.base ||
                        it.remote.address == e.pair.remote.address
                }
            }
        return checklist
            .filter { it.state == CheckState.Succeeded && (it.nomination as? OurNomination.PutOff)?.let { off -> off.until > now } != true }
            .maxWithOrNull(apart.then(bestLast(role)))
    }

    /**
     * The peer has checked another pair both have agreed on beside the selected one, which it does when that one does not answer it or has lost its
     * end there. If the selected one is silent for us too, the best other one takes its place. It comes back when it answers after all and is
     * nominated again: then the peer goes back to it as well. Whether another one was there.
     */
    private fun leaveSilentPair(
        nominated: Selection.Nominated,
        now: Instant,
        out: MutableList<IceOutput>,
    ): Boolean {
        val generation = current
        nominated.consent.doubt = Doubt.None
        val other =
            generation.checklist
                .filter { it !== nominated.entry && generation.isAgreed(it) && it.hasConsent(now) }
                .maxWithOrNull(bestLast(generation.role)) ?: replacement(now) ?: return false
        nominated.entry.nominatedByPeer = false
        nominated.entry.nominatedByUs = false
        startCheck(nominated.entry, CheckPurpose.Connectivity, now, out)
        if (generation.isAgreed(other)) use(other, now, out) else takeOver(other, now, out)
        return true
    }

    /**
     * Send one RFC 7675 §4.1 consent check: a fresh Binding request with a **new transaction id**,
     * *"transmitted once only"* — explicitly not retransmitted per RFC 8489.
     *
     * So it is deliberately not a [StunTransaction] and does not occupy the pair's one
     * [CheckState.InProgress] slot. Making consent a pair transaction conflated two unrelated things and cost three defects at
     * once: the retransmit chain outlived the revocation window it was supposed to defend (7 requests over
     * 39.5 s at the RFC defaults, versus a 30 s window) and front-loaded its probes so the last ~16 s
     * before revocation had nothing in flight at all; the "one check per pair" slot meant a check still
     * backing off blocked the next one from ever starting; and because [startCheck] marks the pair
     * `InProgress`, a pair with an unanswered consent check sat in a checking state forever, which
     * silently changed how inbound checks and completion were handled. A consent check asks one question —
     * *is the peer still there* — and now touches only the clock that answers it.
     */
    private fun sendConsentCheck(
        nominated: Selection.Nominated,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val entry = nominated.entry
        val remote = nominated.of.signaledCredentials ?: return
        val txid = transactionId(random)
        val outstanding = nominated.consent.outstanding
        // An unanswered check older than the revocation window can never refresh consent — the pair is
        // revoked by then — so the set is bounded by how many checks fit in that window. Evicting the
        // oldest keeps it from being an unbounded ledger on a peer that never answers.
        val ceiling = maxOutstandingConsentChecks()
        while (outstanding.size >= ceiling) outstanding.remove(outstanding.keys.first())
        outstanding[txid] = now
        out +=
            transmit(entry.pair.local.base, entry.pair.remote.address, bindingRequest(nominated.of, entry, txid, nominate = false, remote))
    }

    /**
     * The delay to the next consent check. RFC 7675 §4.1: *"each interval MUST be randomized from between
     * 0.8 and 1.2 times the basic period"*, so a fleet of agents does not synchronize its probes into a
     * thundering herd against a shared relay. The jitter is drawn from the injected [jitter] seam
     * (directive #2), so a scenario still replays bit-for-bit.
     */
    private fun nextConsentDelay(): Duration =
        config.consentInterval * (MIN_CONSENT_JITTER + jitter.next() * (MAX_CONSENT_JITTER - MIN_CONSENT_JITTER))

    /** Whether the pair in use was asked something it has not answered. */
    private val awaitsAnswer: Boolean
        get() {
            val consent = inUse?.consent ?: return false
            return consent.outstanding.isNotEmpty() || consent.questions.hasOpen
        }

    /** Whether the pair in use owes an answer that is overdue. Read for every datagram, and costs nothing. */
    internal val isSilent: Boolean get() = inUse?.consent?.questions?.isSilent == true

    /** Something came over the pair in use. Told of every datagram. */
    internal fun onHeard() {
        inUse?.consent?.questions?.heard()
    }

    /** What the pair in use was asked, and since when it counts as silent ([Questions.silentAt]); null when there is none. */
    internal val questions: Questions? get() = inUse?.consent?.questions

    /** How long an answer of the pair in use may take. */
    internal val answerDue: Duration get() = inUse?.entry?.answerDue ?: Duration.ZERO

    private fun maxOutstandingConsentChecks(): Int {
        val closestSpacing = config.consentInterval * MIN_CONSENT_JITTER
        if (closestSpacing <= Duration.ZERO) return CONSENT_OUTSTANDING_CEILING
        return ((config.consentTimeout / closestSpacing).toInt() + 1).coerceIn(1, CONSENT_OUTSTANDING_CEILING)
    }

    /**
     * A response to one of our consent checks, if that is what this is — reported so the caller can stop.
     *
     * Matched off [Generation.outstandingConsent] rather than [Generation.byTransaction] because consent
     * checks are not transactions (see [sendConsentCheck]). Several may be outstanding at once and a late
     * one still counts: RFC 7675 §4.1 has the agent await responses on the estimated RTT, and on a slow
     * path the RTT genuinely exceeds one interval — dropping a check the moment we paced the next would
     * mean a path with RTT > interval could never refresh consent at all.
     */
    private fun onConsentResponse(
        message: StunMessage,
        source: TransportAddress,
        now: Instant,
    ): Boolean {
        val nominated = inUse ?: return false
        val consent = nominated.consent
        val sentAt = consent.outstanding[message.transactionId] ?: consent.questions.sentAt(message.transactionId) ?: return false
        // It is ours; from here the only question is whether it proves the peer is still there. An error
        // response does not (a 487 is a role statement, not liveness), and neither does one that fails to
        // authenticate or arrives from somewhere other than the pair's remote address (RFC 8445 §7.2.5.2.1).
        if (message.messageType.stunClass != StunClass.SuccessResponse) return true
        val remote = nominated.of.signaledCredentials ?: return true
        if (!withKey(remote.password) { message.verifyMessageIntegrity(it, config.bufferFactory) }) return true
        if (source != nominated.entry.pair.remote.address) return true
        shown(nominated.entry.pair.local.base, source, ShownBy.Answer)
        // This response proves the path, so every check it overtook is moot — including ones still
        // outstanding, whose answers would tell us nothing this one has not already.
        if (consent.questions.wasMissed(now)) nominated.entry.answeredAfterASleep() else nominated.entry.answeredAfter(now - sentAt)
        consent.questions.answered()
        consent.outstanding.clear()
        consent.lastResponseAt = now
        consent.doubt = Doubt.None
        if (now - consent.since >= SETTLING) consent.settled = true
        return true
    }

    // ---- inbound datagrams --------------------------------------------------------------------------

    private fun onDatagram(
        event: IceEvent.DatagramReceived,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val message = (StunMessage.decode(event.data) as? StunDecodeResult.Success)?.message ?: return
        // `finally`, because every handler below is dense with early returns — an unauthenticated check,
        // an unknown ufrag, a role conflict answered — and each one is an exit that owes the decode's
        // views (see [StunMessage.release]). Releasing on the success path alone would give the chunk
        // back only for the packets that did everything right, which is the opposite of what a peer
        // sending junk should cost us.
        //
        // Safe because nothing survives the call: the agent reads attributes into value types (String,
        // Long, TransportAddress) and `StunTransaction.onResponse` returns the message without storing
        // it. The buffer `event.data` itself is NOT freed here — the drive loop still owns it and
        // releases it after `handle`, under the last-reader rule.
        try {
            if (message.messageType.method != StunMethod.Binding) return
            when (message.messageType.stunClass) {
                StunClass.Request -> onInboundCheck(message, event.localBase, event.source, now, out)
                StunClass.SuccessResponse, StunClass.ErrorResponse -> onInboundResponse(message, event.source, now, out)
                StunClass.Indication -> Unit
            }
        } finally {
            message.release()
        }
    }

    private fun onInboundCheck(
        request: StunMessage,
        localBase: TransportAddress,
        source: TransportAddress,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        if (answerProposedGenerationCheck(request, localBase, source, out)) return
        val generation = current
        // RFC 7675 §5.1: once consent is revoked, nothing arriving on this generation may revive it — and
        // §5.1's "MUST cease transmission on that 5-tuple" means we do not even answer. A *retained*
        // generation is a different matter: it is alive, deliberately still carrying data across a restart,
        // and its consent checks must still be answered. Delegating rather than returning outright keeps
        // that true without relying on an argument about which combinations are reachable.
        if (generation.consentRevoked) {
            answerReplacedGenerationCheck(request, localBase, source, now, out)
            return
        }
        // Authenticate with our own password (RFC 8445 §7.3): USERNAME `<ourUfrag>:<theirUfrag>` + MI.
        // Then read attributes ONLY from the MI-covered prefix (RFC 8489 §14.5): a MITM who does not know
        // the password can splice attributes (e.g. USE-CANDIDATE) after a valid MI and fix the unkeyed
        // FINGERPRINT — both checks still pass — so trusting the tail would let it hijack nomination/role.
        if (!withKey(generation.localCredentials.password) { request.verifyMessageIntegrity(it, config.bufferFactory) }) {
            answerReplacedGenerationCheck(request, localBase, source, now, out)
            return
        }
        val covered = request.attributesCoveredByMessageIntegrity() ?: return
        val username = covered.firstOrNull { it.type == StunAttributeType.Username }?.asText() ?: return
        if (username.substringBefore(':') != generation.localCredentials.ufrag.value) return
        val localCandidate = generation.localCandidates.firstOrNull { it.base == localBase } ?: return
        generation.verify(source)
        shown(localBase, source, ShownBy.Check)

        // Role-conflict resolution (RFC 8445 §7.3.1.1): the agent with the larger tie-breaker ends up
        // CONTROLLING in both directions — the controlling agent keeps its role (487s the peer) or switches
        // to controlled; the controlled agent switches to controlling or 487s the peer.
        val peerControlling = covered.firstOrNull { it.type == IceAttributes.ICE_CONTROLLING }?.asTieBreaker()
        val peerControlled = covered.firstOrNull { it.type == IceAttributes.ICE_CONTROLLED }?.asTieBreaker()
        if (!generation.roleConflictResolved && generation.role == IceRole.Controlling && peerControlling != null) {
            generation.roleConflictResolved = true
            if (generation.tieBreaker >= peerControlling) {
                out += transmit(localBase, source, roleConflictResponse(request.transactionId))
                return
            }
            switchRole(IceRole.Controlled)
        } else if (!generation.roleConflictResolved && generation.role == IceRole.Controlled && peerControlled != null) {
            generation.roleConflictResolved = true
            if (generation.tieBreaker >= peerControlled) {
                switchRole(IceRole.Controlling)
            } else {
                out += transmit(localBase, source, roleConflictResponse(request.transactionId))
                return
            }
        }

        generation.reachedBy += localBase to source
        // Learn a peer-reflexive remote candidate for an unknown source (RFC 8445 §7.3.1.3).
        val remoteCandidate =
            generation.remoteCandidates.firstOrNull { it.address == source }
                ?: learnPeerReflexive(
                    source,
                    covered.firstOrNull { it.type == IceAttributes.PRIORITY }?.asPriority(),
                    localCandidate.component,
                    now,
                    out,
                )

        val nominatedByPeer = covered.firstOrNull { it.type == IceAttributes.USE_CANDIDATE } != null
        if (generation.holdsBack(localCandidate)) {
            answerHeldBack(generation, request.transactionId, localBase, source, nominatedByPeer, out)
            return
        }

        // Reply with a success response echoing the mapped (source) address (RFC 8445 §7.3.1.2).
        out += transmit(localBase, source, bindingSuccess(request.transactionId, source, generation.localCredentials.password))
        if (inUse?.isBetween(localBase, source) == true) onSign(PathSign.PeerHeard, now, out)

        // By address, not by candidate: a check that overtook the peer's description made its address known as peer-reflexive, and the
        // pair that is checked is the one with the host candidate the description then named for the same address.
        fun ofThis() =
            generation.checklist.firstOrNull { it.pair.local.base == localBase && it.pair.remote.address == remoteCandidate.address }
        if (ofThis() == null) formPairs(now, out) // there was no room for it, and now there is
        val entry = ofThis()
        if (entry == null) {
            // Without the peer's credentials there is no pair to check yet, but its nomination holds for the one that is to come: the
            // peer has its answer and does not nominate again.
            if (nominatedByPeer && generation.role == IceRole.Controlled) generation.nominatedEarly += localBase to source
            return
        }

        // A triggered check (RFC 8445 §7.3.1.4): (re)schedule this pair, promptly.
        if (nominatedByPeer && generation.role == IceRole.Controlled) entry.nominatedByPeer = true
        askedBy(entry, now)
        when (val state = entry.state) {
            CheckState.Succeeded -> {
                if (entry.nominatedByPeer) selectPair(entry, now, out)
                if (generation.isAgreed(entry)) weighAgainst(entry, request.transactionId, now, out)
                if (entry.nomination is OurNomination.PutOff) {
                    entry.nomination = OurNomination.Free // the peer asks there itself now, so it wants the pair
                    nominate(now, out)
                }
            }
            // The peer just reached us, so the path works now, while a check of ours that got no answer may be seconds away from its next
            // try. The same request goes out once more; its transaction, and an answer still on its way, stay.
            is CheckState.InProgress -> repeatCheck(entry, state.check, now, out)
            CheckState.Waiting, CheckState.Frozen, CheckState.Failed, is CheckState.Resting ->
                if (atOnce.take(now)) {
                    startCheck(entry, CheckPurpose.Connectivity, now, out)
                } else {
                    entry.state = CheckState.Waiting
                    armPacing(now)
                }
        }
        maybeComplete(out)
    }

    /**
     * A check to an end that [Generation.holdsBack]. The peer was told of that end, so it is answered (RFC 8445 section 7.3), and we do not ask back.
     * What we do not accept is a nomination there, and that is said with an error (section 7.3.1.5): one that asks to try again while the head start
     * lasts, and one that is final when the data has gone to a preferred end.
     *
     * A peer that nominates with its first check of a pair (section 5 of RFC 5245 calls it aggressive) gets no answer before the head start is over. It does
     * not know yet whether the pair works, and an error may say that it does not: Firefox gives the pair up for any but 487. Its repetitions are answered
     * once we know. For libwebrtc, which nominates so where the pair is better than the one it uses, 500 and no answer are the same: it asks again.
     */
    private fun answerHeldBack(
        generation: Generation,
        id: TransactionId,
        localBase: TransportAddress,
        source: TransportAddress,
        nominates: Boolean,
        out: MutableList<IceOutput>,
    ) {
        val password = generation.localCredentials.password
        val pair = localBase to source
        if (!nominates) generation.answeredWhileHeld += pair
        val response =
            when {
                !nominates -> bindingSuccess(id, source, password)
                generation.start is HeadStart.Won -> bindingError(id, StunErrorCode(BAD_REQUEST, "Bad Request"), password)
                pair in generation.answeredWhileHeld -> bindingError(id, StunErrorCode(SERVER_ERROR, "Server Error"), password)
                else -> return
            }
        out += transmit(localBase, source, response)
    }

    /**
     * A check for the proposed generation: the peer has our offer and its answer is still on the way. It is answered, its source is
     * the peer's (RFC 8445 section 7.3.1.3), and a nomination in it holds for the pair that is to come; no check of ours can go out
     * before the answer brings the peer's credentials. A role conflict waits for our own checks to meet it.
     */
    private fun answerProposedGenerationCheck(
        request: StunMessage,
        localBase: TransportAddress,
        source: TransportAddress,
        out: MutableList<IceOutput>,
    ): Boolean {
        val proposed = (proposal as? Proposal.Made)?.generation ?: return false
        val password = proposed.localCredentials.password
        if (!withKey(password) { request.verifyMessageIntegrity(it, config.bufferFactory) }) return false
        val covered = request.attributesCoveredByMessageIntegrity() ?: return true
        val username = covered.firstOrNull { it.type == StunAttributeType.Username }?.asText() ?: return true
        if (username.substringBefore(':') != proposed.localCredentials.ufrag.value) return true
        val local = proposed.localCandidates.firstOrNull { it.base == localBase } ?: return true
        proposed.verify(source)
        shown(localBase, source, ShownBy.Check)
        if (proposed.remoteCandidates.none { it.address == source }) {
            forgetOldestLearned(proposed)
            proposed.remoteCandidates +=
                peerReflexive(source, covered.firstOrNull { it.type == IceAttributes.PRIORITY }?.asPriority(), local.component)
        }
        val nominates = covered.any { it.type == IceAttributes.USE_CANDIDATE }
        if (proposed.holdsBack(local)) {
            answerHeldBack(proposed, request.transactionId, localBase, source, nominates, out)
            return true
        }
        if (nominates && proposed.role == IceRole.Controlled) proposed.nominatedEarly += localBase to source
        out += transmit(localBase, source, bindingSuccess(request.transactionId, source, password))
        return true
    }

    /**
     * A check that does not authenticate against the current generation may still belong to the
     * **retained** one: the peer has not learned our new credentials yet (its answer is still in
     * signaling) and is refreshing consent on the pair we are deliberately still carrying data over. Its
     * consent clock (RFC 7675 §5.1) would otherwise expire mid-restart and tear down exactly the session
     * RFC 8445 §9 promises to keep alive, so we answer it — and *only* answer it. No checklist entry, no
     * peer-reflexive learning, no role conflict: it is told that we hear, and that is a sign that the pair in use works.
     *
     * The same holds for a generation our data has [left]: the peer may go over later than we did.
     */
    private fun answerReplacedGenerationCheck(
        request: StunMessage,
        localBase: TransportAddress,
        source: TransportAddress,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val kept = (retained as? RetainedGeneration.Retained)?.generation
        for (previous in listOfNotNull(kept) + left.map { it.generation }) {
            if (answerReplacedGenerationCheck(previous, request, localBase, source, out)) {
                if (inUse?.isBetween(localBase, source) == true) onSign(PathSign.PeerHeard, now, out)
                return
            }
        }
    }

    /** Whether [request] was for [previous] and is answered. */
    private fun answerReplacedGenerationCheck(
        previous: Generation,
        request: StunMessage,
        localBase: TransportAddress,
        source: TransportAddress,
        out: MutableList<IceOutput>,
    ): Boolean {
        val password = previous.localCredentials.password
        if (!withKey(password) { request.verifyMessageIntegrity(it, config.bufferFactory) }) return false
        val covered = request.attributesCoveredByMessageIntegrity() ?: return false
        val username = covered.firstOrNull { it.type == StunAttributeType.Username }?.asText() ?: return false
        if (username.substringBefore(':') != previous.localCredentials.ufrag.value) return false
        if (previous.localCandidates.none { it.base == localBase }) return false
        previous.verify(source)
        shown(localBase, source, ShownBy.Check)
        out += transmit(localBase, source, bindingSuccess(request.transactionId, source, password))
        return true
    }

    private fun onInboundResponse(
        message: StunMessage,
        source: TransportAddress,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        // RFC 7675 consent checks are not transactions and are not on the checklist, so they are matched
        // first, off their own outstanding set. Ordering matters only for clarity — the two id spaces are
        // disjoint — but asking the cheap, specific question first keeps the pair path free of consent.
        if (onConsentResponse(message, source, now)) return
        val entry = generation.byTransaction[message.transactionId] ?: return
        val sentAt = (entry.state as? CheckState.InProgress)?.check?.sent?.get(message.transactionId) ?: return
        // What does not authenticate counts "as if it had never been received" (RFC 8489 section 9.1.4), and the check goes on: the answer may
        // still come, or already be behind a damaged one. An answer from another address than was asked is the same: RFC 8445 section
        // 7.2.5.2.1 has the pair fail, and it does when the check runs out without a better one.
        val remote = generation.signaledCredentials ?: return
        if (!withKey(remote.password) { message.verifyMessageIntegrity(it, config.bufferFactory) }) return
        if (source != entry.pair.remote.address) return
        generation.verify(source)
        worksAt(entry.pair.local.localSocket.ip)
        shown(entry.pair.local.base, source, ShownBy.Answer)
        val covered = message.attributesCoveredByMessageIntegrity() ?: return
        entry.answeredAfter(now - sentAt)
        val purpose = entry.inFlightPurpose // capture before it is cleared
        clearTransaction(entry, becomes = CheckState.Waiting)

        // The nomination "latch" is derived from the checklist, and clearTransaction already cleared this
        // pair's in-flight check — so on any nominating-check outcome it is not in flight any more.
        val wasNominating = purpose == CheckPurpose.Nomination

        if (message.messageType.stunClass == StunClass.ErrorResponse) {
            val code = covered.firstOrNull { it.type == StunAttributeType.ErrorCode }?.asErrorCode()?.code
            if (wasNominating && code == SERVER_ERROR) {
                // The pair answers, and the peer does not want it now. What is asked again after such an error is asked a limited number of times (RFC
                // 8489 section 6.3.4): each waits as long as a nomination without an answer does, and the generation's own time ends it.
                entry.state = CheckState.Succeeded
                entry.answered = Answered.Yes(now)
                entry.nominatedByUs = false
                entry.nomination = OurNomination.PutOff(now + nominationPatience)
                nominate(now, out)
            } else if (code == ROLE_CONFLICT) {
                // Switch only if this conflict hasn't already been resolved by the inbound-check path
                // (else we'd flip back and oscillate); either way, retry the pair under the settled role.
                if (!generation.roleConflictResolved) {
                    generation.roleConflictResolved = true
                    switchRole(generation.role.opposite)
                }
                entry.state = CheckState.Waiting
                generation.turns.giveBack(entry) // the check was refused for our role and says nothing about the path
                armPacing(now) // re-arm pacing so the retry is actually scheduled (it may have gone idle)
            } else {
                failCheck(entry, now)
            }
            return
        }
        entry.state = CheckState.Succeeded
        entry.answered = Answered.Yes(now)
        if (generation.first == FirstPair.None) generation.first = FirstPair.On(entry)
        allowForNomination(now)

        if (wasNominating && generation.role == IceRole.Controlling) {
            selectPair(entry, now, out)
            return
        }
        if (generation.role == IceRole.Controlled && entry.nominatedByPeer) {
            selectPair(entry, now, out)
            if (generation.isAgreed(entry)) weighAgainst(entry, message.transactionId, now, out)
            return
        }
        nominate(now, out)
        maybeComplete(out)
    }

    // ---- check + response construction --------------------------------------------------------------

    /** The next check of the list, or the wait for its turn among all agents. */
    private fun startNextCheck(
        ta: Duration,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        val next = generation.nextToCheck()
        val taken = generation.turn
        generation.turn = CheckTurn.None
        if (next != null) {
            val turn = if (taken is CheckTurn.At) taken.time else limit.take(now)
            if (turn > now) {
                generation.turn = CheckTurn.At(turn)
                generation.nextPacingAt = turn
                return
            }
            send(next, CheckPurpose.Connectivity, now, out)
        }
        generation.nextPacingAt = if (generation.hasWaiting()) now + ta else null
    }

    /** A check that does not wait for its turn: see [CheckLimit]. */
    private fun startCheck(
        entry: PairEntry,
        purpose: CheckPurpose,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        limit.takeAtOnce(now)
        send(entry, purpose, now, out)
    }

    private fun send(
        entry: PairEntry,
        purpose: CheckPurpose,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        val remote = generation.signaledCredentials ?: return
        val txid = transactionId(random)
        // One check at a time: this one takes the place of any that is under way, whose request goes back.
        clearTransaction(entry, becomes = CheckState.Waiting)
        val nominate = purpose == CheckPurpose.Nomination && generation.role == IceRole.Controlling
        if (nominate) entry.nominatedByUs = true
        val policy = if (generation.isRetry(entry)) policyOfRetry else policyOfAll(generation.checklist.size)
        val transaction = StunTransaction(txid, bindingRequest(generation, entry, txid, nominate, remote), policy)
        entry.state = CheckState.InProgress(InFlightCheck(transaction, purpose, startedAt = now, sentAgainAt = now))
        generation.turns.take(entry)
        driveTransaction(entry, transaction.handle(StunTransactionEvent.Start, now), now, out)
    }

    /** At most once per RTO, so two agents cannot keep triggering each other. */
    private fun repeatCheck(
        entry: PairEntry,
        check: InFlightCheck,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        if (now - check.sentAgainAt < config.checkPolicy.rto) return
        sendAgain(entry, check, now, out)
    }

    private fun sendAgain(
        entry: PairEntry,
        check: InFlightCheck,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        check.sentAgainAt = now
        repetition(entry, check, now, out)
    }

    /**
     * Under an id of its own, so that the answer says which one it is to and with that how long an answer takes: a pair is given up by that time ([ask]),
     * and a check whose answers take longer than the first repetition would never tell it. To the peer it is one more check of the same pair.
     */
    private fun repetition(
        entry: PairEntry,
        check: InFlightCheck,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val remote = current.signaledCredentials ?: return
        val nominate = check.purpose == CheckPurpose.Nomination && current.role == IceRole.Controlling
        val id = transactionId(random)
        check.sent[id] = now
        current.byTransaction[id] = entry
        val request = bindingRequest(current, entry, id, nominate, remote)
        out += transmit(entry.pair.local.base, entry.pair.remote.address, request)
    }

    /**
     * The Binding request an outbound check carries (RFC 8445 §7.2.2): USERNAME `<theirUfrag>:<ourUfrag>`,
     * the priority we would give the resulting peer-reflexive candidate, our role and tie-breaker, keyed
     * with the *remote* password. Shared by connectivity/nomination checks and RFC 7675 consent checks,
     * which differ only in [nominate] and in what the caller does with the result — a consent check is
     * an ordinary Binding request, and building it a second way would be how the two drift apart.
     *
     * [remote] is passed in rather than read off the generation, so the "have we been signaled yet?"
     * question is answered once by the caller that can actually act on the answer — instead of being
     * asserted away with a `!!` on a reachability argument, which is what #84 removed.
     */
    private fun bindingRequest(
        generation: Generation,
        entry: PairEntry,
        txid: TransactionId,
        nominate: Boolean,
        remote: IceCredentials,
    ): ReadBuffer {
        val prflxPriority = IceCandidate.computePriority(CandidateType.PeerReflexive, entry.pair.local.component)
        val builder =
            StunMessageBuilder
                .of(StunClass.Request, StunMethod.Binding, txid, config.bufferFactory)
                .addText(StunAttributeType.Username, "${remote.ufrag.value}:${generation.localCredentials.ufrag.value}")
                .addUInt(IceAttributes.PRIORITY, prflxPriority.toUInt()) // a 32-bit field
                .addULong(
                    if (generation.role == IceRole.Controlling) IceAttributes.ICE_CONTROLLING else IceAttributes.ICE_CONTROLLED,
                    generation.tieBreaker.value.toULong(),
                )
        if (nominate) builder.addFlag(IceAttributes.USE_CANDIDATE)
        return withKey(remote.password) { builder.addMessageIntegrity(it).addFingerprint().encode() }
    }

    private fun driveTransaction(
        entry: PairEntry,
        outputs: List<StunTransactionOutput>,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        for (output in outputs) {
            when (output) {
                is StunTransactionOutput.SendRequest -> {
                    val check = (entry.state as? CheckState.InProgress)?.check ?: continue
                    if (check.sent.isEmpty()) {
                        check.sent[check.transaction.transactionId] = now
                        current.byTransaction[check.transaction.transactionId] = entry
                        out += transmit(entry.pair.local.base, entry.pair.remote.address, output.datagram)
                    } else {
                        output.datagram.freeIfNeeded() // the same request again, in whose place one with an id of its own goes
                        repetition(entry, check, now, out)
                    }
                }
                // The transaction is over, but the *outcome* is [onInboundResponse]'s to set. Waiting is the honest
                // interim, and deliberately the state the machine makes progress from: an edit that ever
                // forgot to set the outcome would leave a pair that gets re-checked, not one parked
                // forever, which is exactly how the old InProgress-with-no-transaction bug behaved.
                is StunTransactionOutput.Completed -> clearTransaction(entry, becomes = CheckState.Waiting)
                is StunTransactionOutput.Failed -> {
                    clearTransaction(entry, becomes = CheckState.Failed)
                    failCheck(entry, now)
                }
            }
        }
    }

    /**
     * Retire the in-flight check on [entry] and move the pair to [becomes].
     *
     * The successor state is a required argument, and that is the whole point: the previous shape let a
     * caller drop the transaction and say nothing about the pair, which left it `InProgress` forever (see
     * [CheckState]). Now every caller has to answer the question that was silently getting answered wrong.
     */
    private fun clearTransaction(
        entry: PairEntry,
        becomes: CheckState,
    ) {
        // Returns without touching [becomes] when nothing is in flight, so a caller sweeping the whole
        // checklist cannot clobber the state of a pair that was never checking. Defensive rather than
        // load-bearing: today's only sweep runs on an already-terminal generation, and removing this
        // early return fails no test. It is kept because it preserves the pre-fusion `?: return`
        // semantics exactly, and a future caller that sweeps a *live* checklist would otherwise silently
        // rewrite states it never checked.
        val inFlight = (entry.state as? CheckState.InProgress)?.check ?: return
        current.byTransaction -= inFlight.sent.keys
        // Dropping a transaction is not the same as finishing one: nothing will deliver it a response or
        // a timeout now, so `goTerminal` — the only place its request buffer is released — would never
        // run. Consent revocation sweeps the whole checklist through here, which made a revoked session
        // leak one request per pair still in flight.
        inFlight.transaction.abandon()
        entry.state = becomes
    }

    /** The first pair carries data as long as it is on the checklist, valid, and has answered in the time of a consent. Else the best such pair does. */
    private fun findFirstPairAgain(now: Instant) {
        val generation = current
        val usable = generation.checklist.filter { it.hasConsent(now) }
        val first = (generation.first as? FirstPair.On)?.entry ?: return
        if (first in usable) return
        val other = usable.maxWithOrNull(bestLast(generation.role))
        generation.first = if (other == null) FirstPair.None else FirstPair.On(other)
    }

    /**
     * How a check is repeated while there are [pairs]: at least each [IceConfig.LONGEST_GAP], and all together no more than one each [SPACE_OF_REPETITIONS], as
     * RFC 8445 section 14.3 has the time between two of them grow with the number of checks. Nothing says when a network that was dead is back.
     */
    private fun policyOfAll(pairs: Int): StunRetransmitPolicy =
        config.checkPolicy.withGapsUpTo(maxOf(IceConfig.LONGEST_GAP, config.checkPolicy.rto, SPACE_OF_REPETITIONS * pairs))

    private fun Generation.isRetry(entry: PairEntry): Boolean =
        entry.answered == Answered.NotYet && (second as? Second.Kept)?.let { it.entry === entry && it.trial == Trial.Again } == true

    /** For a pair that does not answer any more and is only asked whether its network is back: three requests, the last of which has eight seconds for its answer. */
    private val policyOfRetry: StunRetransmitPolicy =
        config.checkPolicy.copy(maxTransmissions = minOf(config.checkPolicy.maxTransmissions, REQUESTS_OF_RETRY))

    /** The first answer says that the network carries: the nomination has the time for which the pair may carry data ([IceConfig.establishmentTimeout]). */
    private fun allowForNomination(now: Instant) {
        val generation = current
        val deadline = generation.establishmentDeadline ?: return
        if (generation.nominationHas == NominationHas.ItsTime) return
        generation.nominationHas = NominationHas.ItsTime
        generation.establishmentDeadline = maxOf(deadline, now + minOf(config.consentTimeout, config.establishmentTimeout))
    }

    /**
     * That a check failed says something about its pair and nothing about the agent: the peer may still reach us, more candidates may come, and what refused
     * the check may let the next one through (RFC 8863 section 3). So as long as the agent looks for its path the pair is checked again, which section
     * 6.1.4.2 of RFC 8445 leaves to it, and only [IceConfig.establishmentTimeout] ends the search.
     */
    private fun failCheck(
        entry: PairEntry,
        now: Instant,
    ) {
        val generation = current
        entry.state = if (generation.isSearching) CheckState.Resting(now + IceConfig.LONGEST_GAP) else CheckState.Failed
        entry.answered = Answered.NotYet
        if ((generation.second as? Second.Kept)?.entry === entry) generation.second = Second.None
        findFirstPairAgain(now)
    }

    private fun selectPair(
        entry: PairEntry,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        when (val before = generation.selection) {
            // After [Selection.EndGone]: the peer nominates another one, or answers our earlier nomination of it. That is a path again.
            Selection.None, is Selection.EndGone -> useOrAsk(entry, now, out)
            // More than one can be nominated, when the controlling agent got no answer in time. Both agents then take the best of those
            // that answer (as RFC 5245 section 8.1.1.2 has it), whatever order they come in.
            is Selection.Nominated ->
                when {
                    entry === before.entry -> maybeComplete(out)
                    // One that is kept ready for when the pair on a preferred end dies is not a reason to leave it.
                    generation.start.preferred.let {
                        it.isNotEmpty() &&
                            it.holds(
                                before.entry.pair.local,
                            ) &&
                            !it.holds(entry.pair.local)
                    } -> Unit
                    bestLast(generation.role).compare(entry, before.entry) > 0 -> useOrAsk(entry, now, out)
                }
            // A revoked nomination is not a vacancy. That is the whole of #75: expiry used to null the selected pair, which unlatched this
            // guard and let the next inbound check re-nominate the pair whose consent had just died — and because the resurrection
            // republished `path` as Nominated it erased its own evidence.
            is Selection.Revoked -> Unit
        }
    }

    /**
     * The peer has just checked [other], or answered on it: a reason to ask whether the pair in use still answers, when both sides may use [other] as
     * well. [reason] is that check; its repetitions are none. Without consent [other] could not take over, so it is asked too.
     */
    private fun weighAgainst(
        other: PairEntry,
        reason: TransactionId,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val used = current.selection as? Selection.Nominated ?: return
        if (other === used.entry || !used.weigh(other, reason)) return
        if (used.consent.doubt == Doubt.None) used.ask(now)
        if (!other.hasConsent(now)) startCheck(other, CheckPurpose.Connectivity, now, out)
    }

    /**
     * By priority, and by their addresses where that is the same, the controlling agent's first: so the two agents, which both compare, never
     * come to different pairs.
     */
    private fun bestLast(role: IceRole): Comparator<PairEntry> {
        fun PairEntry.end(of: IceRole) = if (of == role) pair.local.address else pair.remote.address
        return compareBy(
            { it.pair.priority(role) },
            { it.end(IceRole.Controlling).toString() },
            { it.end(IceRole.Controlled).toString() },
        )
    }

    /** Has the pair in use checked now, and gives it the time that its answers take. */
    private fun Selection.Nominated.ask(now: Instant) {
        consent.questions.doubt(now)
        consent.doubt = Doubt.Until(now + maxOf(nominationPatience, entry.answerDue))
    }

    /**
     * The last answer on a nominated pair may be longer ago than a consent lasts (RFC 7675 section 5.1), or so long that it would end before the next answer.
     * Then it is used when it answers again.
     */
    private fun useOrAsk(
        entry: PairEntry,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val afterAnAnswer = now + config.consentTimeout / 2
        if (entry.hasConsent(afterAnAnswer)) use(entry, now, out) else startCheck(entry, CheckPurpose.Connectivity, now, out)
    }

    /** [entry] carries the data from now on. */
    private fun use(
        entry: PairEntry,
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val generation = current
        // The pair has answered, so the consent clock starts with a real round trip behind it (RFC 7675 §4.1) — which is why
        // [Consent.lastResponseAt] need not be nullable.
        val answeredAt = (entry.answered as? Answered.Yes)?.at ?: now
        val isFresh = now - answeredAt < config.consentInterval
        generation.selection =
            Selection.Nominated(
                entry,
                Consent(
                    since = now,
                    lastResponseAt = answeredAt,
                    nextCheckAt = if (isFresh) now + nextConsentDelay() else now,
                    questions = Questions(entry.budget, jitter),
                ),
                of = generation,
            )
        generation.endsItsSearch()
        if ((generation.second as? Second.Kept)
                ?.entry
                ?.pair
                ?.local
                ?.base == entry.pair.local.base
        ) {
            generation.second = Second.None
        }
        settleHeadStart(entry)
        (retained as? RetainedGeneration.Retained)?.pair?.let { left += Left(it.of, it.consent.lastResponseAt + config.consentTimeout) }
        retained = RetainedGeneration.None
        publishPath(out)
        transition(IceConnectionState.Connected(entry.pair), out)
        maybeComplete(out)
    }

    /** With a pair on a preferred address the other ends are out of use for good: a peer that nominates several must not take the data back to one of them. */
    private fun settleHeadStart(chosen: PairEntry) {
        val generation = current
        val preferred = generation.start.preferred
        if (preferred.isEmpty()) return
        if (!preferred.holds(chosen.pair.local)) {
            generation.start = HeadStart.None
            return
        }
        generation.start = HeadStart.Won(preferred)
        for (entry in generation.checklist) {
            if (!generation.holdsBack(entry.pair.local)) continue
            clearTransaction(entry, becomes = CheckState.Failed)
            entry.state = CheckState.Failed
        }
    }

    private fun maybeComplete(out: MutableList<IceOutput>) {
        val generation = current
        val chosen = generation.selected ?: return
        val pending =
            generation.checklist.any { it.state == CheckState.Waiting || it.state is CheckState.InProgress }
        if (!pending && generation.state is IceConnectionState.Connected) {
            transition(IceConnectionState.Completed(chosen.pair), out)
        }
    }

    private fun learnPeerReflexive(
        source: TransportAddress,
        priorityHint: Long?,
        component: ComponentId,
        now: Instant,
        out: MutableList<IceOutput>,
    ): IceCandidate {
        val prflx = peerReflexive(source, priorityHint, component)
        forgetOldestLearned(current)
        findFirstPairAgain(now)
        current.remoteCandidates += prflx
        formPairs(now, out)
        return prflx
    }

    /**
     * A NAT may give the peer a new address again and again, so the oldest learned one makes room. Never the one in use; one the peer has
     * nominated, which it does once, only when there is no other, and one with a check under way or still to go only before that.
     */
    private fun forgetOldestLearned(generation: Generation) {
        val learned = generation.remoteCandidates.filterIsInstance<IceCandidate.PeerReflexive>()
        if (learned.size < MAX_LEARNED_CANDIDATES) return
        val carrying = (generation.first as? FirstPair.On)?.entry?.takeIf { generation.selection == Selection.None }
        val spare = learned.filter { it != generation.selected?.pair?.remote && it != carrying?.pair?.remote }
        val nominated =
            generation.nominatedEarly.mapTo(HashSet()) { it.second } +
                generation.checklist.filter { it.nominatedByPeer }.map { it.pair.remote.address }
        val underWay =
            generation.checklist
                .filter { it.state is CheckState.InProgress || it.state == CheckState.Waiting }
                .mapTo(HashSet()) { it.pair.remote.address }
        val oldest =
            spare.firstOrNull { it.address !in nominated && it.address !in underWay }
                ?: spare.firstOrNull { it.address !in nominated }
                ?: spare.first()
        for (entry in generation.checklist) if (entry.pair.remote == oldest) clearTransaction(entry, becomes = CheckState.Failed)
        generation.checklist.removeAll { it.pair.remote == oldest }
        generation.nominatedEarly.removeAll { it.second == oldest.address }
        generation.reachedBy.removeAll { it.second == oldest.address }
        generation.answeredWhileHeld.removeAll { it.second == oldest.address }
        generation.remoteCandidates -= oldest
        if (!generation.names(oldest.address)) generation.verified -= oldest.address
        generation.turns.forget(oldest.address)
    }

    private fun peerReflexive(
        source: TransportAddress,
        priorityHint: Long?,
        component: ComponentId,
    ): IceCandidate =
        IceCandidate.PeerReflexive(
            address = source,
            base = source, // a learned remote candidate: the peer's base is unknown, so the source stands in
            component = component,
            transport = IceTransport.Udp,
            foundation = Foundation.of(CandidateType.PeerReflexive, source.ip(), serverIp = null, transport = IceTransport.Udp),
            priority = priorityHint ?: IceCandidate.computePriority(CandidateType.PeerReflexive, component),
            relatedAddress = source,
        )

    // ---- role, restart, state -----------------------------------------------------------------------

    private fun switchRole(to: IceRole) {
        if (current.role == to) return
        current.role = to
        sortChecklist()
    }

    /**
     * RFC 8445 §9. The proposed generation **inherits the role**: §9 forbids redetermining it, and inheriting by construction is
     * stronger than asserting it afterwards. The role is taken again when the proposal is adopted, as a conflict may have settled it since.
     */
    private fun onRestart(
        generation: IceGeneration,
        out: MutableList<IceOutput>,
    ) {
        proposal = Proposal.Made(newGeneration(current.role, generation))
        publishState(out)
        publishPath(out)
    }

    /** The ICE half of a rolled back restart offer — see [IceEvent.RollbackRestart]. */
    private fun onRollbackRestart(out: MutableList<IceOutput>) {
        proposal = Proposal.None
        publishState(out)
        publishPath(out)
    }

    /** The peer has answered the proposed restart, if there is one: it takes the current generation's place. */
    private fun adoptProposal(
        now: Instant,
        out: MutableList<IceOutput>,
    ) {
        val adopted = (proposal as? Proposal.Made)?.generation ?: return
        val outgoing = current
        // Its in-flight checks are over: the new generation has its own credentials, so no answer to them can ever be matched. Their
        // request buffers are released here because nothing else will deliver those transactions an end.
        outgoing.abandonInFlight()
        // A restart on top of one that has not nominated keeps the ORIGINAL retained generation: that is the one still carrying
        // application data, and the one in between owns nothing to preserve.
        //
        // A generation whose consent was revoked is not retained. Retention exists to do two things §9 promises — keep data flowing on
        // the old pair and keep answering the peer's consent checks on it — and RFC 7675 §5.1 forbids both on a 5-tuple whose consent is
        // gone. Retaining it would republish `path` as Restarting over a dead pair: continuity claimed over a closed door.
        //
        // The peer may have gone over to that one in between all the same: its last checks and their answers are on their way. So it is kept like
        // any other the data has left.
        when (val chosen = outgoing.selection) {
            is Selection.Nominated -> retained = RetainedGeneration.Retained(chosen)
            Selection.None, is Selection.EndGone ->
                if (outgoing.verified.isNotEmpty()) left += Left(outgoing, now + config.consentTimeout)
            is Selection.Revoked -> Unit
        }
        adopted.role = outgoing.role
        current = adopted
        proposal = Proposal.None
        publishState(out)
        publishPath(out)
        beginHeadStart(now)
        if (adopted.supply == LocalSupply.Ended) endWithoutLocalEnds(now, out)
    }

    private fun newGeneration(
        role: IceRole,
        generation: IceGeneration,
    ): Generation =
        Generation(
            role = role,
            localCredentials = generation.credentials,
            tieBreaker = TieBreaker.random(random),
        )

    private fun pathNow(): IcePath {
        val chosen = current.selected
        if (chosen != null) return if (proposal == Proposal.None) IcePath.Nominated(chosen.pair) else IcePath.Restarting(chosen.pair)
        val previous = (retained as? RetainedGeneration.Retained)?.generation?.selected ?: return IcePath.Unnominated
        return IcePath.Restarting(previous.pair)
    }

    private fun stateNow(): IceConnectionState {
        val proposed = (proposal as? Proposal.Made)?.generation ?: return current.state
        // Nothing to answer from, and nothing that still carries data: waiting for the peer's answer would be waiting for nothing.
        val hopeless = proposed.supply == LocalSupply.Ended && pathNow() == IcePath.Unnominated
        return if (hopeless) IceConnectionState.Failed(IceFailureReason.NoLocalCandidates) else IceConnectionState.New
    }

    private fun publishPath(out: MutableList<IceOutput>) {
        val path = pathNow()
        if (publishedPath == path) return
        publishedPath = path
        out += IceOutput.PathChanged(path)
    }

    private fun transition(
        newState: IceConnectionState,
        out: MutableList<IceOutput>,
    ) {
        current.state = newState
        publishState(out)
    }

    private fun publishState(out: MutableList<IceOutput>) {
        val newState = stateNow()
        if (publishedState == newState) return
        publishedState = newState
        out += IceOutput.ConnectionStateChanged(newState)
    }

    // ---- STUN message helpers -----------------------------------------------------------------------

    private fun bindingSuccess(
        transactionId: TransactionId,
        mapped: TransportAddress,
        password: IcePassword,
    ): ReadBuffer =
        withKey(password) { key ->
            StunMessageBuilder
                .of(StunClass.SuccessResponse, StunMethod.Binding, transactionId, config.bufferFactory)
                .addXorAddress(StunAttributeType.XorMappedAddress, mapped, transactionId)
                .addMessageIntegrity(key)
                .addFingerprint()
                .encode()
        }

    private fun roleConflictResponse(transactionId: TransactionId): ReadBuffer =
        bindingError(transactionId, StunErrorCode(ROLE_CONFLICT, "Role Conflict"), current.localCredentials.password)

    private fun bindingError(
        transactionId: TransactionId,
        error: StunErrorCode,
        password: IcePassword,
    ): ReadBuffer =
        withKey(password) { key ->
            StunMessageBuilder
                .of(StunClass.ErrorResponse, StunMethod.Binding, transactionId, config.bufferFactory)
                .add(RawAttribute.ofErrorCode(error, config.bufferFactory))
                .addMessageIntegrity(key)
                .addFingerprint()
                .encode()
        }

    private fun transmit(
        fromBase: TransportAddress,
        to: TransportAddress,
        data: ReadBuffer,
    ): IceOutput.Transmit = IceOutput.Transmit(fromBase, to, data)

    /**
     * Derive the short-term MESSAGE-INTEGRITY key for [password], run [block] over it, and release it.
     *
     * Every keyed operation here — verifying an inbound check, signing an outbound one — only *reads* the
     * key, so its lifetime is exactly this call. It used to be allocated per packet and dropped, which on
     * a native factory is not a GC's problem to solve: an established session verifies a check every
     * consent interval, forever.
     *
     * Deriving it once per credentials set would be better still, but a cached key is a buffer held for
     * the life of the generation, and that is indistinguishable from a leak to the pool accounting
     * `BufferLifecycleTest` asserts on. Scoping it keeps the invariant exact and still costs only a pool
     * hit; the cache wants a generation-scoped release path first.
     */
    private inline fun <T> withKey(
        password: IcePassword,
        block: (ReadBuffer) -> T,
    ): T {
        val text = password.value
        // Sized exactly rather than by the 3-bytes-per-char upper bound: an ICE password is
        // `ice-char` (RFC 8445 §5.3, ASCII) in every implementation, so the bound only ever
        // over-allocated, and this buffer comes from the injected factory — on a pooled one, a
        // three-times-oversized request can take a larger chunk class for the whole call.
        val buffer = config.bufferFactory.allocate(maxOf(1, Utf8.Lenient.size(text)).bytes, ByteOrder.BIG_ENDIAN)
        buffer.writeText(text, Utf8.Lenient)
        buffer.resetForRead()
        try {
            return block(buffer)
        } finally {
            buffer.freeNativeMemory()
        }
    }

    private fun sameFamily(
        a: TransportAddress,
        b: TransportAddress,
    ): Boolean = (a.ip is IpAddress.V4) == (b.ip is IpAddress.V4)

    /**
     * Whether the peer's ICE credentials have been signaled (RFC 8445 §7.3). No check can be built or
     * authenticated without them, so this gates pairing, pacing and every outbound request.
     *
     * Sealed rather than a nullable `IceCredentials?`, because the nullable was read with `!!` at two
     * sites whose safety rested on a *reachability argument* — "you cannot be building a check without
     * credentials". Reachability arguments are exactly what the `selectPair` guard was resting on until
     * consent expiry quietly invalidated it. The session layer already models the same fact this way
     * (`PeerConnection.RemoteIceCredentials`); this brings `webrtc-ice` in line with it.
     */
    private sealed interface RemotePeer {
        /** No offer/answer has carried the peer's ufrag/pwd yet — nothing can be checked. */
        data object Unsignaled : RemotePeer

        /** The peer's [credentials] arrived from signaling; pairing and checks can proceed. */
        class Signaled(
            val credentials: IceCredentials,
            /** The interval the two of us agreed on. */
            val ta: Duration,
        ) : RemotePeer
    }

    /**
     * Some local addresses are tried before the others in a generation that is to move the data to them, while the pair it replaces still carries it.
     * Whoever chooses, we or the peer, chooses among the pairs that answer, and the first of those is often the one there was. So the others ask
     * nothing and answer nothing until the time is up.
     */
    private sealed interface HeadStart {
        data object None : HeadStart

        /** It begins with the peer's answer. */
        class Promised(
            val addresses: Set<IpAddress>,
        ) : HeadStart

        class Running(
            val addresses: Set<IpAddress>,
            val until: Instant,
        ) : HeadStart

        /** The pair in use stands on one of [addresses]. */
        class Won(
            val addresses: Set<IpAddress>,
        ) : HeadStart

        val preferred: Set<IpAddress>
            get() =
                when (this) {
                    None -> emptySet()
                    is Promised -> addresses
                    is Running -> addresses
                    is Won -> addresses
                }
    }

    /** The turn among all agents that the next check of the list has taken and waits for. */
    private sealed interface CheckTurn {
        data object None : CheckTurn

        class At(
            val time: Instant,
        ) : CheckTurn
    }

    /** Why the single in-flight check on a pair is being sent (RFC 8445 §7). RFC 7675 consent is *not* a
     *  member: it is not a pair check, does not retransmit, and never changes the pair's state — keeping
     *  it out of this enum is what stops the checklist and the consent clock sharing one slot again. */
    private enum class CheckPurpose { Connectivity, Nomination }

    /** A pair's one in-flight STUN transaction bundled with its [purpose] — a purpose cannot exist
     *  without a live transaction, so a stale "nominating but nothing in flight" latch can't occur. */
    private class InFlightCheck(
        val transaction: StunTransaction,
        val purpose: CheckPurpose,
        val startedAt: Instant,
        /** When the peer last made us repeat it out of turn; its start before that. */
        var sentAgainAt: Instant,
        var refusal: SendRefusal = SendRefusal.None,
    ) {
        /** The id of each time it was sent, and when. */
        val sent = LinkedHashMap<TransactionId, Instant>()
    }

    /** What became of a check the system did not let out. */
    private sealed interface SendRefusal {
        data object None : SendRefusal

        class AgainAt(
            val time: Instant,
        ) : SendRefusal

        /** Refused again, it waits for its transaction, whose own repetitions were never touched (RFC 8489 section 6.2.1). */
        data object SentAgain : SendRefusal
    }

    /**
     * Where a pair stands on the checklist (RFC 8445 §6.1.2.6).
     *
     * The in-flight check lives **inside** [InProgress] rather than in a field beside the state, because
     * as two independent fields they desynchronised and that desync shipped a bug: `clearTransaction`
     * dropped the transaction without touching the state, so a consent check that timed out left its pair
     * `InProgress` *with nothing in flight*, permanently. That parked pair then counted as pending in
     * [maybeComplete] (so the agent could never reach `Completed`) and made [onInboundCheck] take its
     * `InProgress` arm forever — which is what hid the consent-resurrection bug (#75) for as long as it
     * existed. Here, retiring a check cannot be written without also saying what the pair becomes.
     */
    private sealed interface CheckState {
        /** Waiting on its foundation — a same-foundation pair is checked first (the frozen algorithm). */
        data object Frozen : CheckState

        /** Unfrozen and eligible to be checked when the pacing timer (Ta) next fires. */
        data object Waiting : CheckState

        /** [check] is on the wire, awaiting a response or a retransmission. */
        class InProgress(
            val check: InFlightCheck,
        ) : CheckState

        /** The last completed check succeeded — the pair is valid and may be nominated. */
        data object Succeeded : CheckState

        /** The last completed check failed (timed out, or an unrecoverable error response), and the pair is checked again at [until]. */
        class Resting(
            val until: Instant,
        ) : CheckState

        /** The last completed check failed, and nobody looks for a path any more. */
        data object Failed : CheckState
    }

    /** Whether a pair has answered a check of ours, which makes it valid; it stays so while it is asked again for the nomination. */
    private sealed interface Answered {
        data object NotYet : Answered

        /** Last at [at]: what may go to the peer without a further answer is counted from there (RFC 7675 section 5.1). */
        class Yes(
            val at: Instant,
        ) : Answered
    }

    /** Whether we may nominate a pair. */
    private sealed interface OurNomination {
        data object Free : OurNomination

        /** The peer has asked to try again, and not before [until]. */
        class PutOff(
            val until: Instant,
        ) : OurNomination
    }

    /** The pair that takes the data when the one in use dies. */
    private sealed interface Second {
        data object None : Second

        /** It is asked at [askAt] whether it still answers. */
        class Kept(
            val entry: PairEntry,
            var askAt: Instant,
            val trial: Trial,
        ) : Second

        /** It has not answered since it was chosen, and others may be better. */
        val isOnTrial: Boolean get() = this is Kept && trial == Trial.First && entry.answered == Answered.NotYet
    }

    /** Whether a pair was chosen as the second one because it answers or was never asked, or because its address has worked before and there is no other. */
    private enum class Trial { First, Again }

    /** Whether a pair was kept ready, or was to be. One whose turn has passed without an answer has no second one. */
    private enum class AsSecond { NotTried, Tried }

    /** When the peer checked a pair last that was not in use. */
    private sealed interface Asked {
        data object Never : Asked

        class At(
            val time: Instant,
        ) : Asked
    }

    /** The pair that carries data until one is nominated. */
    private sealed interface FirstPair {
        data object None : FirstPair

        class On(
            val entry: PairEntry,
        ) : FirstPair
    }

    /**
     * Mutable checklist state for a pair. Kept separate from the immutable [CandidatePair] identity so the
     * identity stays a clean map key and a diffable fixture value.
     *
     * [nominatedByPeer] is the one genuine boolean here: the peer sent USE-CANDIDATE, a fact orthogonal
     * to where the pair sits on the checklist. So is [answered], which [state] cannot say: a valid pair that is asked again for the
     * nomination is [CheckState.InProgress].
     */
    private class PairEntry(
        var pair: CandidatePair,
        val budget: CheckBudget,
    ) {
        var state: CheckState = CheckState.Waiting
        var nominatedByPeer: Boolean = false
        var answered: Answered = Answered.NotYet
        var asSecond: AsSecond = AsSecond.NotTried
        var asked: Asked = Asked.Never

        var roundTrip: RoundTrip = RoundTrip.NotMeasured
            private set

        /**
         * How long an answer may take before it is overdue: what RFC 6298 section 2.2 makes of the first measured round trip, not less than the time to a
         * retransmission, and no more than a second, or half as much again as the round trip where that is longer.
         */
        var answerDue: Duration = budget.space
            private set

        fun answeredAfter(time: Duration) {
            roundTrip = RoundTrip.Measured(time)
            answerDue = maxOf(budget.space, minOf(time * 3, maxOf(1.seconds, time * 1.5)))
        }

        /** Nobody was there when the answer came, so how long it took is not known, and it is told again how long one took before. */
        fun answeredAfterASleep() {
            (roundTrip as? RoundTrip.Measured)?.let { roundTrip = RoundTrip.Measured(it.time) }
        }

        var nomination: OurNomination = OurNomination.Free

        /** We have sent a nominating check on it, so the peer may use it whether we got its answer or not. */
        var nominatedByUs: Boolean = false

        val transaction: StunTransaction? get() = (state as? CheckState.InProgress)?.check?.transaction
        val inFlightPurpose: CheckPurpose? get() = (state as? CheckState.InProgress)?.check?.purpose
    }

    /**
     * Release everything this agent still holds — every in-flight check's request buffer, in the current
     * generation and in a retained one.
     *
     * The agent is sans-io and owns no sockets, so this is not a lifecycle in the usual sense; it exists
     * because `StunTransaction` releases its request only when it *finishes*, and a session that closes
     * mid-check finishes nothing. [IceMachine.release] calls it, which is the one place that knows the
     * session is over. Idempotent: `abandon()` is.
     */
    public fun close() {
        current.abandonInFlight()
        (retained as? RetainedGeneration.Retained)?.generation?.abandonInFlight()
    }

    /**
     * One **ICE generation** (RFC 8445 §9): the credentials the agent advertises plus every piece of
     * state derived from them. A restart swaps the whole object, so "what a restart resets" is answered
     * by membership here rather than by a list of assignments that can silently fall out of date.
     *
     * [role] lives here so a rollback restores the role the retained generation actually settled on, but
     * a restart *inherits* it rather than redetermining it (§9 → §6.1.1).
     */

    private class Generation(
        var role: IceRole,
        val localCredentials: IceCredentials,
        val tieBreaker: TieBreaker,
    ) {
        var remote: RemotePeer = RemotePeer.Unsignaled

        /**
         * The signaled credentials, or null when the peer has not been signaled yet. A *narrowing
         * accessor*, not stored state: [remote] is the field, and this is the idiomatic way to consume a
         * sealed type at the sites whose answer is "then do X, otherwise bail". The point of #84 was to
         * delete the two `!!` reads that rested on a reachability argument, not to ban `as?`.
         */
        val signaledCredentials: IceCredentials? get() = (remote as? RemotePeer.Signaled)?.credentials
        val localCandidates: MutableList<IceCandidate> = mutableListOf()
        var supply: LocalSupply = LocalSupply.Open
        val remoteCandidates: MutableList<IceCandidate> = mutableListOf()
        val checklist: MutableList<PairEntry> = mutableListOf()
        val byTransaction: HashMap<TransactionId, PairEntry> = HashMap()

        var start: HeadStart = HeadStart.None

        /** Whether [local] waits for the others' head start, or has lost by it. */
        fun holdsBack(local: IceCandidate): Boolean {
            val preferred = start.preferred
            return preferred.isNotEmpty() &&
                !preferred.holds(local) &&
                (second as? Second.Kept)
                    ?.entry
                    ?.pair
                    ?.local
                    ?.base != local.base
        }

        /** The pair that is kept ready beside the one in use. */
        var second: Second = Second.None

        /** Whether a pair waits for its check, and may have it now. */
        fun hasWaiting(): Boolean = checklist.any { it.state == CheckState.Waiting && !holdsBack(it.pair.local) }

        val turns = Turns()

        /**
         * The waiting pair to check next ([Turn]), then the one whose addresses have had the fewest turns, and by priority among equals. The
         * order of RFC 8445 section 6.1.4.2 alone tries the best address with each of the peer's before it comes to the last one, which with 24
         * on each side takes 26 seconds of the 30 there are.
         */
        fun nextToCheck(): PairEntry? =
            checklist
                .filter { it.state == CheckState.Waiting && !holdsBack(it.pair.local) }
                .minWithOrNull(compareBy({ turns.next(it) }, { turns.of(it) })) // the first of equals, and the list is by priority

        /** Where the peer is: the addresses a check or an answer of its came from and verified, the latest last. */
        val verified = LinkedHashSet<TransportAddress>()

        /** Whether a candidate the peer signaled has [address]; one that was learned from a check does not count. */
        fun names(address: TransportAddress): Boolean = remoteCandidates.any { it.address == address && it !is IceCandidate.PeerReflexive }

        fun verify(address: TransportAddress) {
            verified -= address // it becomes the latest
            verified += address
            if (verified.size <= MAX_VERIFIED) return
            verified.first { it != selected?.pair?.remote?.address }.let { verified -= it }
        }

        /** Takes a signaled candidate of the peer's; whether it is a new one. */
        fun hear(candidate: IceCandidate): Boolean {
            if (remoteCandidates.any { it.address == candidate.address && it.type == candidate.type }) return false
            // Known from an early check already, and now by its name; with a checklist, [nameLearned] does this.
            if (checklist.isEmpty()) remoteCandidates.removeAll { it.address == candidate.address && it is IceCandidate.PeerReflexive }
            return !isFull && remoteCandidates.add(candidate)
        }

        /** Whether the peer has signaled as many as are kept; those learned from its checks do not count. */
        val isFull: Boolean get() = remoteCandidates.count { it !is IceCandidate.PeerReflexive } >= MAX_SIGNALED_CANDIDATES

        /** Local bases and peer addresses the peer nominated before there was a pair for them. */
        val nominatedEarly = HashSet<Pair<TransportAddress, TransportAddress>>()

        /** Local bases at which the peer's checks arrived, and from where. As many as there can be pairs with the candidates that are kept. */
        val reachedBy = HashSet<Pair<TransportAddress, TransportAddress>>()

        /** Local bases that waited and peer addresses whose plain check was answered there: the peer knows that the pair works. */
        val answeredWhileHeld = HashSet<Pair<TransportAddress, TransportAddress>>()

        /**
         * Abandon every check still in flight, releasing the request buffer each one holds.
         *
         * A transaction releases its request in `goTerminal`, which a response or a timeout reaches. A
         * generation that is simply **discarded** — by a restart, a rollback, or the session closing —
         * delivers neither, so without this its in-flight requests are never freed.
         */
        fun abandonInFlight() {
            for (entry in checklist) (entry.state as? CheckState.InProgress)?.check?.transaction?.abandon()
            byTransaction.clear()
        }

        var state: IceConnectionState = IceConnectionState.New

        /** What this generation has nominated, and — for [Selection.Nominated] — its consent clock. */
        var selection: Selection = Selection.None
        var first: FirstPair = FirstPair.None

        /** The nominated pair application data, or null when none is — never nominated, or
         *  consent revoked. Callers that may still *make* a selection must test [Selection.None]
         *  instead: a null here is also what a revoked generation looks like, and the two must not act
         *  alike (that conflation is precisely the resurrection). */
        val selected: PairEntry? get() = (selection as? Selection.Nominated)?.entry

        /** RFC 7675 §5.1 revoked this generation's consent, so it is finished: it runs no checks, takes
         *  no nomination, answers nothing, and clocks nothing. Recovery is a *new* generation. */
        val consentRevoked: Boolean get() = selection is Selection.Revoked

        // A role conflict is resolved AT MOST ONCE per ICE generation (RFC 8445 §7.3.1.1): the inbound-check
        // path and the 487-response path must not both flip the role, or a glare oscillates.
        var roleConflictResolved: Boolean = false
        var nextPacingAt: Instant? = null
        var turn: CheckTurn = CheckTurn.None
        var establishmentDeadline: Instant? = null
        var nominationHas: NominationHas = NominationHas.TheTimeOfTheSearch

        /** Whether it looks for its path. */
        val isSearching: Boolean
            get() = selection == Selection.None && establishmentDeadline != null && state !is IceConnectionState.Failed

        /** A path was found or the time is up: what rests is not checked again. */
        fun endsItsSearch() {
            establishmentDeadline = null
            for (entry in checklist) if (entry.state is CheckState.Resting) entry.state = CheckState.Failed
        }

        /** How many pairs answered their last check, or answered one and are being asked again for the nomination. */
        val workingPairs: Int
            get() = checklist.count { it.state == CheckState.Succeeded || it.inFlightPurpose == CheckPurpose.Nomination }
    }

    /** How long the search may still go on once a pair has answered. */
    private enum class NominationHas { TheTimeOfTheSearch, ItsTime }

    /**
     * What a check of a pair would tell. Every address has its first turn before any has another one, the relays after those that need none: a check
     * over a relay is answered at once, and one that has to open a way through a translator is not.
     */
    private enum class Turn { BothNew, OneNew, NewByRelay, Again }

    /** How often each address was checked, ours and the peer's. */
    private class Turns {
        private val ours = HashMap<TransportAddress, Int>()
        private val theirs = HashMap<TransportAddress, Int>()

        fun next(entry: PairEntry): Turn {
            val relays = listOf(entry.pair.local, entry.pair.remote).count { it is IceCandidate.Relayed }
            val untried = listOf(ofOurs(entry), ofTheirs(entry)).count { it == 0 }
            return when {
                relays == 0 && untried == 2 -> Turn.BothNew
                relays == 0 && untried == 1 -> Turn.OneNew
                relays == 1 && untried > 0 -> Turn.NewByRelay
                else -> Turn.Again
            }
        }

        fun of(entry: PairEntry): Int = ofOurs(entry) + ofTheirs(entry)

        fun take(entry: PairEntry) = add(entry, 1)

        fun giveBack(entry: PairEntry) = add(entry, -1)

        fun forget(peer: TransportAddress) {
            theirs -= peer
        }

        private fun ofOurs(entry: PairEntry): Int = ours[entry.pair.local.base] ?: 0

        private fun ofTheirs(entry: PairEntry): Int = theirs[entry.pair.remote.address] ?: 0

        private fun add(
            entry: PairEntry,
            count: Int,
        ) {
            ours[entry.pair.local.base] = (ofOurs(entry) + count).coerceAtLeast(0)
            theirs[entry.pair.remote.address] = (ofTheirs(entry) + count).coerceAtLeast(0) // forgotten meanwhile
        }
    }

    /**
     * What this generation has nominated, and whether that nomination is still alive.
     *
     * Sealed rather than a `selected: PairEntry?` plus a `consentRevoked: Boolean`, because those two
     * fields can encode a state that must not exist — *nominated and revoked at once* — and the whole
     * defect this replaces was two call sites disagreeing about which half of that pair to read.
     * `selectPair`'s "first nomination wins" guard tested only the null, so the instant consent expiry
     * nulled it the guard came undone and the very next inbound check re-nominated the pair whose consent
     * had just died. As three cases the compiler asks, at each site, which of *never*, *now* and *no
     * longer* is meant — and [Revoked] is not [None], so nothing can drift back into treating it as
     * "free to nominate".
     */
    private sealed interface Selection {
        /** Nothing nominated yet in this generation; it may still nominate. */
        data object None : Selection

        /** [entry] is nominated and carrying data, and [consent] is the RFC 7675 clock keeping it. */
        class Nominated(
            val entry: PairEntry,
            val consent: Consent,
            /** The generation it is of. */
            val of: Generation,
        ) : Selection {
            fun isBetween(
                localBase: TransportAddress,
                remote: TransportAddress,
            ): Boolean = entry.pair.local.base == localBase && entry.pair.remote.address == remote

            private val weighed = HashMap<PairEntry, TransactionId>()

            /** Whether [reason] speaks for [other] for the first time: each is a reason to ask once whether [entry] still answers. */
            fun weigh(
                other: PairEntry,
                reason: TransactionId,
            ): Boolean = weighed.put(other, reason) != reason
        }

        /**
         * The local end under [entry] is gone, and there was no other pair to go over to. We nominate nothing more in this generation (RFC 8445
         * section 8.1.1); a pair the peer nominates on another end, or our earlier nomination of one that is answered, ends this.
         */
        class EndGone(
            val entry: PairEntry,
        ) : Selection

        /**
         * Consent on [entry] expired (RFC 7675 §4.1) — **terminal for the generation**. §5.1: *"After
         * consent is lost, the same ICE credentials MUST NOT be used on the affected 5-tuple again. That
         * means that a new session, or an ICE restart, is needed."* [entry] is kept rather than dropped so
         * the dead pair stays nameable in diagnostics; it is never re-selected.
         *
         * It carries **no [Consent]**, and that is the point: revocation does not *clear* the clock, it
         * leaves it unrepresentable. An outstanding check on a revoked pair cannot be forgotten about,
         * because there is nowhere to put one.
         */
        class Revoked(
            val entry: PairEntry,
        ) : Selection
    }

    /**
     * The RFC 7675 consent clock for a nominated pair — and it lives **inside** [Selection.Nominated]
     * rather than beside it on [Generation], because every field here is meaningless without a pair to
     * refresh consent *on*. Held as three loose fields it re-created in miniature exactly the soup
     * [Selection] exists to remove: a `nextCheckAt` armed with nothing selected, an outstanding-id ledger
     * surviving revocation, and a `lastResponseAt` that had to be nullable — forcing a null check on a
     * state that cannot occur, since nomination *is* a proven round trip.
     *
     * Now [lastResponseAt] is non-null by construction, revocation drops the clock with the case that
     * owned it, and a rollback builds a fresh one instead of resetting three fields and hoping the list
     * is complete.
     */
    private class Consent(
        /** When the pair was selected. */
        val since: Instant,
        /** When the peer last proved it is still there. Never null: [selectPair] starts it at nomination. */
        var lastResponseAt: Instant,
        /** When the next check goes out — paced independently of any still-outstanding one (§4.1). */
        var nextCheckAt: Instant,
        /** What is asked beside the checks for consent. */
        val questions: Questions,
        /** Transaction ids sent but not yet answered, and when; insertion-ordered, bounded by the revocation window. */
        val outstanding: LinkedHashMap<TransactionId, Instant> = LinkedHashMap(),
        /** Whether an answer is due before the clock itself asks for one. */
        var doubt: Doubt = Doubt.None,
        /** The peer has answered on this pair when any other nomination would long have come. */
        var settled: Boolean = false,
    )

    private sealed interface Doubt {
        data object None : Doubt

        /** Another pair takes over when none has come by [time]. */
        class Until(
            val time: Instant,
        ) : Doubt
    }

    /** Whether a generation may still get local candidates ([IceEvent.NoLocalEnds]). */
    private enum class LocalSupply { Open, Ended }

    /** Whether a restart waits for the peer's answer (see [IceEvent.Restart]). */
    private sealed interface Proposal {
        data object None : Proposal

        /** [generation] has no remote credentials, so it checks nobody and nothing is ever in flight in it. */
        class Made(
            val generation: Generation,
        ) : Proposal
    }

    /**
     * Whether an ICE restart is in flight, and if so the generation still carrying application data. A
     * sealed pair rather than a nullable field because the two cases drive different behaviour on two
     * separate paths (path publication and answering the peer's old-credential checks) — the
     * situation where a null would be read as "nothing to do" on one of them and mean the opposite.
     */
    private sealed interface RetainedGeneration {
        /** No restart in flight — the current generation is the only one. */
        data object None : RetainedGeneration

        /** A restart is in flight, and [pair] of the outgoing generation carries the data and keeps its consent. */
        class Retained(
            val pair: Selection.Nominated,
        ) : RetainedGeneration {
            val generation: Generation get() = pair.of
        }
    }

    /**
     * A generation our data has left for the next one. The peer goes over when it has the nomination, which may take it seconds, and sends to the old
     * ends until then: they stay open and answer, but send nothing else. The first data over the new pair says that it has gone over
     * ([onPeerFollowed]), and what is on its way then has [IN_FLIGHT]. A peer that sends no data says nothing, so it ends at [until] in any case:
     * when the consent of the old pair would, which nobody asks for any more.
     */
    private class Left(
        val generation: Generation,
        var until: Instant,
    )

    /**
     * Which of the peer's generations a trickled candidate names (RFC 8838 §3.1) — the routing decision,
     * as four cases the compiler makes every call site answer.
     *
     * Written as a sealed set rather than "a nullable ufrag plus a couple of booleans" for the reason
     * [Selection] is: the flag encoding admits combinations that must not exist (untagged *and*
     * superseded; unapplied *and* current), and each real answer carries different data — [Untagged]
     * carries none, [SupersededGeneration] carries the ufrag to report, [UnappliedGeneration] carries the
     * ufrag to file it under. An `else` branch here would silently swallow a case added later, which is
     * exactly how "we'll handle that generation properly next time" becomes a lost candidate.
     */
    private sealed interface CandidateRoute {
        /** No generation named — apply to the current one (pre-RFC-8838-§3.1 behaviour, unchanged). */
        data object Untagged : CandidateRoute

        /** Names the generation whose credentials are applied right now — apply it. */
        data object AppliedGeneration : CandidateRoute

        /** Names a generation the peer has already left — discard it, and say so. */
        data class SupersededGeneration(
            val ufrag: Ufrag,
        ) : CandidateRoute

        /** Names a generation not applied (yet) — hold it, bounded, until it is. */
        data class UnappliedGeneration(
            val ufrag: Ufrag,
        ) : CandidateRoute
    }

    /** The peer's currently applied ICE generation, as signaled. Sealed for the same reason
     *  [RemotePeer] is: "never signaled" and "signaled X" drive different routing, and a null would be
     *  read as the wrong one of them at exactly one call site. */
    private sealed interface RemoteGeneration {
        /** The peer has never signaled credentials — no generation to be late for, or early for. */
        data object None : RemoteGeneration

        /** [ufrag] names the peer's generation whose candidates are checkable now. */
        data class Applied(
            val ufrag: Ufrag,
        ) : RemoteGeneration
    }

    /** A candidate parked until the generation it names is applied — the ufrag is its filing key. */
    private class HeldCandidate(
        val ufrag: Ufrag,
        val candidate: IceCandidate,
    )

    private companion object {
        /** What was sent before the peer went over has arrived by then: an agent keeps its other ends as long (RFC 8445 section 8.3.1). */
        val IN_FLIGHT: Duration = 3.seconds

        /** How long after its selection a pair must still answer before the others are given up (RFC 8445 section 8.3.1). */
        val SETTLING: Duration = 3.seconds

        /** The most between two questions to the pair that is kept ready. A router forgets a flow that was quiet for 30 seconds, and consent lasts as long. */
        val SECOND_PAUSE: Duration = 25.seconds
        const val LEAST_OF_PAUSE = 0.8

        /** The most between two times that a pair which does not answer any more is asked. With [REQUESTS_OF_RETRY] that is no more than the questions to one that answers. */
        val RETRY_PAUSE: Duration = 60.seconds
        const val REQUESTS_OF_RETRY = 3

        /** When the third question to a silent pair goes out ([Questions]). That leaves the pairs kept ready 2.5 seconds for their answer until it counts as silent. */
        val LATE: Duration = 1_500.milliseconds

        /** With 80 pairs one that has no answer is asked each four seconds, and with more of them less often. */
        val SPACE_OF_REPETITIONS: Duration = 50.milliseconds

        const val BAD_REQUEST = 400
        const val ROLE_CONFLICT = 487
        const val SERVER_ERROR = 500

        /** Signaled candidates kept for a generation. What is asked of them is bounded by [IceConfig.mostPairs]. */
        const val MAX_SIGNALED_CANDIDATES = 100

        /** As many addresses as a host has at a time, and those it had not long ago. */
        const val MAX_WORKED = 16

        /** Addresses learned from the peer's checks, kept for a generation. */
        const val MAX_LEARNED_CANDIDATES = 100

        /** Each verified address is a signaled or a learned one, unless a restart has ended the learning. */
        const val MAX_VERIFIED = MAX_SIGNALED_CANDIDATES + MAX_LEARNED_CANDIDATES

        // RFC 7675 §4.1: "each interval MUST be randomized from between 0.8 and 1.2 times the basic period".
        // Deliberately not `const`: a const in a private companion is still emitted as a public static
        // field on JVM, and this change alters no public API — `apiCheck` is what caught the difference.
        val MIN_CONSENT_JITTER = 0.8
        val MAX_CONSENT_JITTER = 1.2

        // A hard ceiling on outstanding consent ids, so a pathological config (a consent interval of zero,
        // or a revocation window orders of magnitude larger than it) cannot turn the set into a leak.
        val CONSENT_OUTSTANDING_CEILING = 64

        /**
         * How many superseded remote ufrags stay nameable, so a late candidate for one is discarded
         * *deliberately* rather than mistaken for a future generation and held. Bounded for the same
         * reason: a peer that restarts in a loop must not turn this into a ledger. A ufrag that falls off
         * the end degrades to the safe answer — held, then evicted — never to "applied".
         */
        val MAX_RETIRED_REMOTE_GENERATIONS = 8
    }
}

private fun Set<IpAddress>.holds(local: IceCandidate): Boolean = local.localSocket.ip in this

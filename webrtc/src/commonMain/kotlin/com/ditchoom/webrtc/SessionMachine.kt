package com.ditchoom.webrtc

import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.DtlsCertificate
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.ice.AddressNetwork
import com.ditchoom.webrtc.ice.CandidatePrivacy
import com.ditchoom.webrtc.ice.CheckLimit
import com.ditchoom.webrtc.ice.DataCarrier
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.DefaultNetwork
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.GatheredCandidate
import com.ditchoom.webrtc.ice.GatheringRound
import com.ditchoom.webrtc.ice.GatheringSink
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidateLine
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatherer
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceGeneration
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IceOutput
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.Jitter
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopEnding
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.ice.TurnPermissionRefusal
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.ice.asNetworkRefusal
import com.ditchoom.webrtc.ice.carrier
import com.ditchoom.webrtc.ice.isGatherable
import com.ditchoom.webrtc.ice.localSocket
import com.ditchoom.webrtc.sctp.ErrorDetectionMethodId
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathMtuPolicy
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import com.ditchoom.webrtc.sctp.datachannel.AssociationEnd
import com.ditchoom.webrtc.sctp.datachannel.ChannelArrivals
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sctp.datachannel.SctpRole
import com.ditchoom.webrtc.stun.IpAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What a [SessionMachine] tells the peer connection, on the loop. None of it may block. */
internal interface SessionEvents : ChannelArrivals {
    fun onState(state: PeerConnectionState)

    fun onGathered(candidate: GatheredCandidate)

    /** The generation of [ufrag] gets no more of them. */
    fun onGathered(ufrag: Ufrag)

    fun onDiagnostic(diagnostic: SessionDiagnostic)

    /** A restart may help: nothing comes over the pair in use any more and the host has another address, or one came too late for the last restart. */
    fun onRestartHelps(why: RestartReason)

    /** Nothing comes over the pair in use any more, and no other address is known. The system may have one and not have said so: a dead Wi-Fi passes for a good one for ten seconds. */
    fun onSilent()

    /** The host can use an address that the peer cannot be told of any more: [SessionMachine.wantsMove] may say yes now. */
    fun onNewWay()

    /** The peer is verified and [channels] can be opened. */
    fun onChannels(channels: ChannelsOnWire)

    /** Nothing more can come of the session, for [end]. It takes itself down, and [onOver] follows. Told at most once. */
    fun onConcluded(end: ConnectionEnd)

    /** What [SessionMachine.refuse] began is done. */
    fun onRefused()

    /** The session has ended, for [end]; [remaining] says what of it is still running. Told once. */
    fun onOver(
        end: ConnectionEnd,
        remaining: Remaining,
    )
}

/** What an ended session still does. */
internal enum class Remaining {
    /** Nothing: its loop is ending. */
    Nothing,

    /** Its peer has been told and its host ends are closed; the loop lives on, briefly, to give relays back to their servers. */
    RelaysReturning,
}

/**
 * Everything a session has on the wire, as the one machine its loop drives: gathering at the bottom, ICE, DTLS, the certificate
 * check and the data channels above. After each flush it looks at what the layers have become and derives the connection's state
 * from that, in [derive] and nowhere else.
 *
 * Confined to the loop. The peer connection reaches it through posted commands only.
 */
internal class SessionMachine(
    private val network: LoopNetwork,
    private val loop: DatagramLoop,
    role: IceRole,
    generation: IceGeneration,
    private val config: PeerConnectionConfig,
    certificate: DtlsCertificate,
    dtlsConfig: DtlsConfig,
    limit: CheckLimit,
    private val events: SessionEvents,
    jitter: Jitter = Jitter.fresh(),
) : DatagramMachine,
    GatheringSink,
    LoopEnding {
    /** What ended the session for good. ICE failures are not here: another generation mends them. */
    private sealed interface Verdict {
        data object None : Verdict

        class Final(
            val end: ConnectionEnd,
        ) : Verdict
    }

    private sealed interface Farewell {
        data object NotYet : Farewell

        /** The association is shutting down (RFC 9260 section 9.2), for as long as it takes but not beyond [until]. */
        class Association(
            val until: Nanos,
        ) : Farewell

        /** DTLS and the relays say goodbye; [flushed] when their words have left the machine. */
        class Transport(
            var flushed: Boolean = false,
        ) : Farewell
    }

    /** A description that asks for another association than there is ends the one there is, in these steps, and then the session. */
    private sealed interface Refusal {
        data object None : Refusal

        /** The association says goodbye, for as long as it takes but not beyond [until]. */
        class Closing(
            val reason: DtlsEnd.Failed,
            val until: Nanos,
        ) : Refusal

        /** DTLS says goodbye, in one flush. */
        class Leaving(
            val reason: DtlsEnd.Failed,
        ) : Refusal

        data object Over : Refusal
    }

    private val slot = SecuredSlot(LOCAL, PEER, certificate, dtlsConfig, ::isPathAgreed) { _, dtlsRole -> openChannels(dtlsRole) }
    private val ice =
        IceMachine(
            IceAgent(role, config.iceConfig, generation, limit, jitter),
            slot,
            LOCAL,
            PEER,
            slot::pathMeasured,
            { events.onRestartHelps(RestartReason.Silence(usable.ips())) },
            events::onSilent,
        )
    private val gatherer =
        IceGatherer(network, ice, config.iceConfig.bufferFactory, this, fragmentation(), config.iceConfig.ta, config.spareEnds)
    private val dataPath = DataPathFold()
    private var peerLimit: PeerMessageLimit = PeerMessageLimit.NotYetNegotiated
    private var verdict: Verdict = Verdict.None
    private var refusal: Refusal = Refusal.None
    private var farewell: Farewell = Farewell.NotYet
    private var published: PeerConnectionState = PeerConnectionState.New

    val agent: IceMachine get() = ice

    private fun isPathAgreed(): SecuredSlot.Agreed =
        when (ice.path) {
            IcePath.Unnominated -> SecuredSlot.Agreed.NotYet
            is IcePath.Nominated, is IcePath.Restarting -> SecuredSlot.Agreed.Yes
        }

    val gathering: IceGatherer get() = gatherer

    /** Only an association that measures its path keeps to what it has measured; one that assumes a size needs the routers' help. */
    private fun fragmentation(): EndFragmentation =
        when (config.sctpConfig.pathMtu) {
            PathMtuPolicy.Fixed -> EndFragmentation.Allowed
            is PathMtuPolicy.Discover -> EndFragmentation.Forbidden
        }

    /** What an end of the association means for the connection. The data channels ask while they end, before there is a verdict. */
    private fun endOf(how: AssociationEnd): ConnectionEnd {
        val ended = verdict
        val broken = slot.broken
        val refused = refusal
        val crash = last
        return when {
            ended is Verdict.Final -> ended.end
            crash is PeerConnectionState.Failed -> ConnectionEnd.Failed(crash.why)
            broken is SecuredSlot.Broken.By -> ConnectionEnd.Failed(PeerConnectionFailureReason.Dtls(broken.reason))
            refused is Refusal.Closing -> ConnectionEnd.Failed(PeerConnectionFailureReason.Dtls(refused.reason))
            refused is Refusal.Leaving -> ConnectionEnd.Failed(PeerConnectionFailureReason.Dtls(refused.reason))
            // Whoever closes has closed, whether the peer answers it or not.
            farewell != Farewell.NotYet -> ConnectionEnd.Closed(Side.Here)
            how is AssociationEnd.Failed -> ConnectionEnd.Failed(PeerConnectionFailureReason.Sctp(how.reason))
            how.saidByPeer -> ConnectionEnd.Closed(Side.Peer)
            slot.goodbye == SecuredSlot.Goodbye.LinkLost -> ConnectionEnd.Failed(whyNoPath())
            else -> ConnectionEnd.Closed(Side.Peer)
        }
    }

    /** Whether the association ended with a goodbye, which is the peer's when it was not ours. */
    private val AssociationEnd.saidByPeer: Boolean
        get() =
            when (this) {
                AssociationEnd.InOrder, AssociationEnd.PeerLeft -> true
                AssociationEnd.LinkLost, is AssociationEnd.Failed -> false
            }

    private fun whyNoPath(): PeerConnectionFailureReason.NoPath =
        when (val lost = loss) {
            Loss.None -> PeerConnectionFailureReason.Ice(IceFailureReason.NoLocalCandidates)
            is Loss.Of -> lost.why
        }

    private fun openChannels(role: DtlsRole): DataChannelMachine {
        val channels =
            DataChannelMachine(
                LOCAL,
                PEER,
                path = {
                    when (val carrier = ice.carrier) {
                        DataCarrier.None -> UNKNOWN_PATH
                        is DataCarrier.Riding -> pathShapeOf(carrier.pair)
                    }
                },
                role = if (role == DtlsRole.Client) SctpRole.Client else SctpRole.Server,
                arrivals = events,
                config = config.sctpConfig,
                // Every packet has passed the record layer's authentication, which is what RFC 9653 section 6 asks of a lower layer.
                errorDetection = TransportErrorDetection.Provided(ErrorDetectionMethodId.ZeroChecksum),
                explain = { WebRtcException(endOf(it).kind()) },
                wake = loop::wake,
                sending = ice::applicationSends,
                unanswered = ice::dataUnanswered,
            )
        channels.setPeerMessageLimit(peerLimit)
        events.onChannels(ChannelsOnWire(channels, ::endOf))
        return channels
    }

    // ------------------------------------------------------------------------------------------------ commands

    fun secure(
        role: DtlsRole,
        promised: PromisedFingerprints,
    ) = slot.secure(role, promised)

    /** Whether the handshake with the peer has completed. */
    val hasAssociation: Boolean get() = slot.hasAssociation

    val handshake: HandshakeResult get() = slot.handshake

    /** See [SecuredSlot.changeRole]. */
    fun changeRole(role: DtlsRole): SecuredSlot.RoleChange = slot.changeRole(role)

    /** Hands the certificate back ([SecuredSlot.giveBack]); the session ends without it. */
    fun giveBackCertificate(): DtlsCertificate = slot.giveBack()

    fun setPeerMessageLimit(limit: PeerMessageLimit) {
        peerLimit = limit
        slot.channels?.setPeerMessageLimit(limit)
    }

    /**
     * Proposes the ICE generation a description of ours announces, and answers what its plan is for. DTLS and the association stay
     * (RFC 8842 section 5.5) and ride it when the peer has answered and it nominates.
     */
    fun restart(
        generation: IceGeneration,
        host: DatagramHost,
        now: Nanos,
    ): GatheringRound {
        if (attempt == Attempt.None && !ice.hasProposal) patience = Patience.NotAsked // a new attempt has all of it
        attempt = Attempt.Unanswered
        gatherer.restart(host, now, generation)
        addressesTold = 0
        tellings = Tellings.Something
        derive()
        return gatherer.round
    }

    /** Takes a [restart] back with the description that announced it. */
    fun withdrawRestart(
        host: DatagramHost,
        now: Nanos,
    ) {
        gatherer.rollback(host, now)
        derive()
    }

    /** What the monitor told last of what a candidate can stand on; nothing without one. */
    private var usable: List<LocalInterface> = emptyList()

    /** All it told, as [usable] is what of that can be gathered on. */
    private var onHost: List<LocalInterface> = emptyList()

    /** Whether ICE stands on nothing the host has, or has failed: then a restart is for [wantsRestart] to ask for. */
    private fun isCutOff() = ice.state is IceConnectionState.Failed || !ice.standsOn(onHost)

    /** Whether another restart was asked for because the one under way does not know of an address: once for each. */
    private sealed interface Lack {
        data object NotTold : Lack

        data class ToldIn(
            val round: GatheringRound,
        ) : Lack
    }

    private var lack: Lack = Lack.NotTold

    /**
     * Whether a restart that looks for its pair does not know of an address that came during it and cannot tell the peer of it any more. One
     * that moves a pair which works has its time first, and [wantsMove] asks for the address after it.
     */
    private fun restartLacks(): Boolean {
        if (!hasAssociation || !ice.isSearching || ice.isOnItsWay || !gatherer.lacks()) return false
        val now = Lack.ToldIn(gatherer.round)
        if (lack == now) return false
        lack = now
        return true
    }

    /** What the host has when the watching begins: nothing has changed yet. */
    fun hasAtFirst(
        interfaces: List<LocalInterface>,
        host: DatagramHost,
        now: Nanos,
    ) {
        onHost = interfaces
        usable = interfaces.filter { it.isGatherable }
        ice.setUsable(usable)
        gatherer.hostHas(usable, host, now)
    }

    /**
     * The host has [interfaces] now. What came gets candidates at once where the newest generation may still tell the peer of them, and what went loses
     * them ([IceGatherer.hostHas]).
     *
     * Whether a restart would help: there is an address to gather on, and ICE has failed or stands on none of them, or a restart that is under way
     * did not know of one.
     */
    fun wantsRestart(
        interfaces: List<LocalInterface>,
        host: DatagramHost,
        now: Nanos,
    ): Boolean {
        onHost = interfaces
        usable = interfaces.filter { it.isGatherable }
        ice.setUsable(usable)
        if (verdict == Verdict.None && farewell == Farewell.NotYet) gatherer.hostHas(usable, host, now)
        val lacks = restartLacks()
        return verdict == Verdict.None && usable.isNotEmpty() && (isCutOff() || lacks)
    }

    /** What the monitor told last of the default network. */
    private var default: DefaultNetwork = DefaultNetwork.Untold

    /** The last one there was, and the other one before it. */
    private var latest: DefaultNetwork = DefaultNetwork.Untold
    private var former: DefaultNetwork = DefaultNetwork.Untold

    /** Its addresses that a restart has been asked for, since it is the default one. */
    private var askedFor: Set<IpAddress> = emptySet()

    /**
     * The system sends by [network] now. It says nothing about the pair in use, which goes on; whether to move is for [wantsMove]. A restart that is under
     * way for another reason moves it there as well, unless the pair is silent: then whatever answers first is right, as in [preferred].
     */
    fun defaultIs(network: DefaultNetwork) {
        learnDefault(network)
        if (!ice.isStranded && (ice.hasProposal || ice.isSearching)) wayOn().let { if (it.isNotEmpty()) gatherer.prefer(it) }
    }

    private fun learnDefault(network: DefaultNetwork) {
        default = network
        if (network !is DefaultNetwork.Is) return
        val before = latest
        if (before is DefaultNetwork.Is && before.id == network.id) {
            // All it ever had: the system may take its addresses back before it names the next network, and the pair in use is on one of them.
            latest = network.copy(addresses = before.addresses + network.addresses)
            return
        }
        latest = network
        if (before is DefaultNetwork.Is) {
            former = before
            askedFor = emptySet()
        }
    }

    /**
     * The addresses to move to: those of the default network, when the pair in use still stands on the one before it. A phone that is back on its Wi-Fi
     * keeps mobile for some seconds only, and tells nobody when it ends. A pair on any other network stays where it is.
     */
    private fun wayOn(): Set<IpAddress> {
        val now = default as? DefaultNetwork.Is ?: return emptySet()
        val before = former as? DefaultNetwork.Is ?: return emptySet()
        val at =
            (ice.path.carrier as? DataCarrier.Riding)
                ?.pair
                ?.local
                ?.localSocket
                ?.ip ?: return emptySet()
        return if (before.carries(at) && !now.carries(at)) now.gatherable else emptySet()
    }

    /**
     * Whether to ask for a restart while the pair in use still works. For one of two reasons.
     *
     * To move the data to the default network: once for each address that has, however often this is asked, and not while a restart is under way that may
     * take it there.
     *
     * Or because the host has an address the peer cannot be told of any more: a pair is nominated, or the end of the candidates was told (RFC 8838 section
     * 13: "adding new candidates to the negotiation is possible only through an ICE restart"). The data goes on over the pair there is (RFC 8445 section
     * 9), and [preferred] keeps it on its network.
     */
    fun wantsMove(): Boolean {
        if (verdict != Verdict.None || !hasAssociation) return false
        val to = wayOn()
        val moves = to.any { it !in askedFor } && !ice.isOnItsWay && (!(ice.hasProposal || ice.isSearching) || gatherer.missed(to))
        val lacks = !ice.hasProposal && !ice.isSearching && !isCutOff() && gatherer.lacks()
        if (!moves && !lacks) return false
        askedFor = askedFor + to
        return true
    }

    /**
     * The addresses that come first in a restart of a pair that works: those of the network it is to move to, and if it is to stay those of the network it
     * is on. None when the pair is silent: then whatever answers first is right.
     */
    private fun preferred(): Set<IpAddress> {
        if (ice.isStranded) return emptySet()
        val way = wayOn()
        if (way.isNotEmpty()) return way
        if (ice.isSilent) return emptySet()
        val at =
            (ice.path.carrier as? DataCarrier.Riding)
                ?.pair
                ?.local
                ?.localSocket
                ?.ip ?: return emptySet()
        val stays =
            when (val network = gatherer.networkOf(at)) {
                AddressNetwork.NotKnown -> setOf(at)
                is AddressNetwork.Is -> usable.ips().filterTo(LinkedHashSet()) { gatherer.networkOf(it) == network }
            }
        return if (usable.any { it.address.ip !in stays }) stays else emptySet()
    }

    /** Whether it is known where a restart is to leave the data. */
    private sealed interface Stay {
        data object Known : Stay

        /** The change that led to the generation of [round] had the pair in use asked as well, and it has not answered yet. */
        class WhenItAnswers(
            val round: GatheringRound,
        ) : Stay
    }

    private var stay: Stay = Stay.Known

    /**
     * Carries out [plan]. When it replaces a pair that still works, [preferred] come first. The pair was just asked whether it does, as a rule, and
     * its answer comes before that of the peer to our offer.
     */
    fun gather(
        plan: GatherPlan,
        round: GatheringRound,
        host: DatagramHost,
    ) {
        if (round == gatherer.round) stay = if (ice.isSilent && !ice.isStranded) Stay.WhenItAnswers(round) else Stay.Known
        gatherer.gather(plan, round, host, preferred())
    }

    private fun stayIfAnswered() {
        val waits = stay as? Stay.WhenItAnswers ?: return
        val isOver = waits.round != gatherer.round || !(ice.hasProposal || ice.isSearching)
        if (!isOver && ice.isSilent) return
        stay = Stay.Known
        if (!isOver) preferred().let { if (it.isNotEmpty()) gatherer.prefer(it) }
    }

    /**
     * The system has a network again or a better one, perhaps with the [interfaces] there were. The pair in use is asked at once if it owes an answer.
     * Answers whether a restart would help: also when the path is lost, because one that began while nothing arrived waits longer and longer.
     */
    fun networkIsBetter(
        interfaces: List<LocalInterface>,
        host: DatagramHost,
        now: Nanos,
    ): Boolean {
        ice.hintNetworkBetter()
        val wanted = wantsRestart(interfaces, host, now)
        return wanted || (verdict == Verdict.None && usable.isNotEmpty() && loss is Loss.Of)
    }

    /**
     * A description asks for another association than there is. The one there is is closed as [begin] closes it, within the same time, and
     * then the session has failed for [reason]: from then on nothing is read from it or written to it ([SessionEvents.onRefused]).
     */
    fun refuse(
        reason: DtlsEnd.Failed,
        now: Nanos,
    ) {
        slot.channels?.shutdown()
        refusal = Refusal.Closing(reason, Nanos(now.raw + config.gracefulShutdownTimeout.inWholeNanoseconds))
    }

    /** Takes the refusal one step on after a flush; when it must be looked at again. */
    private fun endRefused(now: Nanos): DatagramWake {
        when (val r = refusal) {
            Refusal.None, Refusal.Over -> return DatagramWake.Idle
            is Refusal.Closing -> {
                if (shuttingDown() && now.raw < r.until.raw) return DatagramWake.at(r.until)
                slot.close(now)
                refusal = Refusal.Leaving(r.reason)
                return DatagramWake.at(now)
            }
            is Refusal.Leaving -> {
                refusal = Refusal.Over
                slot.fail(r.reason, now)
                conclude(ConnectionEnd.Failed(PeerConnectionFailureReason.Dtls(r.reason)))
                events.onRefused()
                return DatagramWake.Idle
            }
        }
    }

    /** The first verdict stands. Nothing can come after it, so the loop ends as if it were stopped, and gives everything back. */
    private fun conclude(end: ConnectionEnd) {
        if (verdict != Verdict.None) return
        verdict = Verdict.Final(end)
        derive()
        events.onConcluded(end)
        loop.stop()
    }

    /** What the peer was told of where we are, in this generation. */
    private sealed interface Tellings {
        /** An address, or nothing was withheld. */
        data object Something : Tellings

        class Withheld(
            val why: WithheldReason,
        ) : Tellings

        fun reasonOf(ice: IceFailureReason): PeerConnectionFailureReason.NoPath =
            when (this) {
                Something -> PeerConnectionFailureReason.Ice(ice)
                is Withheld ->
                    // A path that was there and is gone is not a matter of what was told.
                    if (ice == IceFailureReason.ConsentExpired || ice is IceFailureReason.LocalEndLost) {
                        PeerConnectionFailureReason.Ice(ice)
                    } else {
                        PeerConnectionFailureReason.HostAddressesWithheld(why, ice)
                    }
            }
    }

    private var tellings: Tellings = Tellings.Something
    private var addressesTold = 0

    /** The peer is told a candidate of ours, with an address in it or with a name in its place. */
    fun candidateTold(privacy: CandidatePrivacy) {
        if (privacy is CandidatePrivacy.Obfuscated) {
            if (addressesTold == 0) tellings = Tellings.Withheld(WithheldReason.OnlyNames)
        } else {
            addressesTold++
            tellings = Tellings.Something
        }
    }

    /** One is not told, because its address can get no name. */
    fun candidateWithheld(why: MdnsDeclineReason) {
        val names = (tellings as? Tellings.Withheld)?.why == WithheldReason.OnlyNames
        if (addressesTold == 0 && !names) tellings = Tellings.Withheld(WithheldReason.NoNames(why))
    }

    // ------------------------------------------------------------------------------------------------ gathering

    override fun onGathered(gathered: GatheredCandidate) = events.onGathered(gathered)

    override fun onGathered(ufrag: Ufrag) = events.onGathered(ufrag)

    override fun onNotice(notice: IceGatheringNotice) = events.onDiagnostic(SessionDiagnostic.CandidateUnavailable(notice))

    /** The restart that its coming led to was too early for it. One that is cut off waits for nothing; the others are for [wantsMove]. */
    override fun onOpensTooLate(address: IpAddress) {
        if (verdict != Verdict.None || farewell != Farewell.NotYet) return
        if (isCutOff()) events.onRestartHelps(RestartReason.Opens(address))
        events.onNewWay()
    }

    override fun onRelayRefusal(refusal: TurnPermissionRefusal) =
        events.onDiagnostic(SessionDiagnostic.RelayPermissionRefused(refusal.relay, refusal.peer, refusal.error))

    override fun later(command: LoopCommand) = loop.post(command)

    // ------------------------------------------------------------------------------------------------ turns

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = gatherer.onReady(peer, on, info, now)

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) = gatherer.onDatagram(d, now)

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = gatherer.onCut(from, on, now)

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        events.onDiagnostic(SessionDiagnostic.TransmitFailed(why.asNetworkRefusal()))
        gatherer.onPeerRefused(peer, on, why, now)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        gatherer.onLinkLost(on, why, now)
        loop.wake() // the host may tell this after the flush of its turn
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        stayIfAnswered()
        val wake = gatherer.onFlush(out, now)
        ice.drain(::onIce)
        derive() // first: a peer that is up and gone in one flush was there
        if (refusal == Refusal.None) watchAssociation()
        val refused = endRefused(now)
        if (verdict == Verdict.None && restartLacks()) events.onRestartHelps(RestartReason.Addresses(usable.ips()))
        derive()
        val over = endLost(now)
        return sayGoodbye(now).earlier(wake).earlier(refused).earlier(over)
    }

    /** How long a lost path may still come back. */
    private sealed interface Patience {
        data object NotAsked : Patience

        class Until(
            val end: Nanos,
        ) : Patience

        data object Endless : Patience
    }

    private var patience: Patience = Patience.NotAsked

    /**
     * The restart that is under way. It is one however many offers it takes: an offer that is made again, or taken back and made again, has what is left of
     * the time, or a connection nobody answers would never end.
     */
    private enum class Attempt {
        None,

        /** The peer has answered none of its offers. */
        Unanswered,
    }

    private var attempt = Attempt.None

    /** What the path was lost for last, until there is one again. */
    private sealed interface Loss {
        data object None : Loss

        class Of(
            val why: PeerConnectionFailureReason.NoPath,
        ) : Loss
    }

    private var loss: Loss = Loss.None

    /** What the path is lost for. While a restart is proposed the state of the connection does not say it. */
    private fun lossNow(): Loss =
        when (val current = ice.currentState) {
            is IceConnectionState.Failed -> Loss.Of(tellings.reasonOf(current.reason))
            else -> Loss.None
        }

    /**
     * Ends a session whose path has been lost for as long as the application waits; when it must be looked at again. A restart that waits for
     * the peer's answer is waited for as well, because the answer may never come; one that has it ends by itself.
     */
    private fun endLost(now: Nanos): DatagramWake {
        when (val state = published) {
            is PeerConnectionState.Lost -> loss = Loss.Of(state.why)
            is PeerConnectionState.Connected, is PeerConnectionState.Restarting -> loss = Loss.None
            else -> if (loss == Loss.None) loss = lossNow()
        }
        val lost = loss
        if (lost !is Loss.Of || (published !is PeerConnectionState.Lost && !ice.hasProposal)) {
            patience = Patience.NotAsked
            attempt = Attempt.None
            return DatagramWake.Idle
        }
        if (patience == Patience.NotAsked) {
            val given = config.lostPathPatience
            patience = if (given.isInfinite()) Patience.Endless else Patience.Until(Nanos(now.raw + given.inWholeNanoseconds))
        }
        val until = patience as? Patience.Until ?: return DatagramWake.Idle
        if (now.raw < until.end.raw) return DatagramWake.at(until.end)
        conclude(ConnectionEnd.Failed(lost.why))
        return DatagramWake.Idle
    }

    private fun onIce(output: IceOutput) {
        when (output) {
            is IceOutput.PathChanged ->
                when (val seen = dataPath.observe(output.path.carrier)) {
                    PathObservation.Unchanged, PathObservation.Adopted -> Unit
                    is PathObservation.Migrated -> events.onDiagnostic(SessionDiagnostic.DataPathMigrated(seen.from, seen.to))
                }
            is IceOutput.RemoteCandidateDiscarded ->
                events.onDiagnostic(
                    SessionDiagnostic.RemoteCandidateDiscarded(IceCandidateLine.format(output.candidate), output.reason),
                )
            // An end this session closed itself is no news.
            is IceOutput.LocalEndLost ->
                if (gatherer.holds(output.base)) events.onDiagnostic(SessionDiagnostic.LocalEndLost(output.base))
            is IceOutput.ConnectionStateChanged, is IceOutput.Transmit -> Unit
        }
    }

    private fun watchAssociation() {
        when (val stage = slot.stage) {
            is SecuredSlot.Stage.Failed -> return conclude(ConnectionEnd.Failed(PeerConnectionFailureReason.Dtls(stage.reason)))
            SecuredSlot.Stage.Waiting, SecuredSlot.Stage.GivenBack, is SecuredSlot.Stage.Running -> Unit
        }
        val channels = slot.channels
        if (channels == null) {
            when (slot.goodbye) {
                SecuredSlot.Goodbye.None -> Unit
                SecuredSlot.Goodbye.ByPeer, SecuredSlot.Goodbye.LinkLost -> conclude(endOf(AssociationEnd.LinkLost))
            }
            return
        }
        channels.ending(running = Unit) { how ->
            // An association that dies while there is no path dies of that.
            val lost = published as? PeerConnectionState.Lost
            conclude(if (lost == null || how.saidByPeer) endOf(how) else ConnectionEnd.Failed(lost.why))
        }
        // It has said goodbye and is gone: nothing brings the path back, and nobody waits for that.
        if (channels.state.value == SctpAssociationState.ShutdownReceived && lossNow() is Loss.Of) conclude(endOf(AssociationEnd.PeerLeft))
    }

    /** The connection's state, from what the layers are now. */
    private fun derive() {
        if (told == Told.Over) return // the last state was told with the end
        val ended = verdict
        val iceState = ice.state
        val path = ice.path
        val carrier = ice.carrier
        val state =
            when {
                ended is Verdict.Final -> ended.end.state()
                iceState is IceConnectionState.Failed -> PeerConnectionState.Lost(tellings.reasonOf(iceState.reason))
                slot.channels == null -> PeerConnectionState.Connecting
                path is IcePath.Restarting -> PeerConnectionState.Restarting(SelectedPath.Known(path.previous))
                // Nominated or not: what is nominated later is another path, and no other state.
                carrier is DataCarrier.Riding -> PeerConnectionState.Connected(SelectedPath.Known(carrier.pair))
                else -> PeerConnectionState.Connecting
            }
        if (state != published) {
            val before = published
            published = state
            events.onState(state)
            // Whoever sends is told, because only the application can bring the connection back.
            if (state is PeerConnectionState.Lost) {
                slot.channels?.stall(WebRtcException(state.why.kind()))
            } else if (before is PeerConnectionState.Lost) {
                slot.channels?.resume()
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ ending

    /** What the association may take, and after it what the relays may. Whoever closes waits for the first only ([tellOver]). */
    override val budget: Duration get() = config.gracefulShutdownTimeout + RELAYS_RETURN

    override fun begin(now: Nanos) {
        slot.channels?.shutdown()
        farewell = Farewell.Association(until = Nanos(now.raw + config.gracefulShutdownTimeout.inWholeNanoseconds))
    }

    /** Takes the goodbye one step on after a flush; when the next one is due. The peer hears DTLS's also when it never answered the association's. */
    private fun sayGoodbye(now: Nanos): DatagramWake =
        when (val f = farewell) {
            Farewell.NotYet -> DatagramWake.Idle
            is Farewell.Association ->
                if (shuttingDown() && now.raw < f.until.raw) {
                    DatagramWake.at(f.until)
                } else {
                    slot.close(now)
                    gatherer.beginClose()
                    farewell = Farewell.Transport()
                    DatagramWake.at(now)
                }
            is Farewell.Transport -> {
                if (!f.flushed && !gatherer.isOver) {
                    loop.post(
                        LoopCommand { host, at ->
                            gatherer.closeHosts(host, at)
                            tellOver(Remaining.RelaysReturning)
                        },
                    )
                }
                f.flushed = true
                DatagramWake.Idle
            }
        }

    /** Whether the association has a goodbye to finish and a path to say it on. */
    private fun shuttingDown(): Boolean {
        if (ice.carrier == DataCarrier.None) return false
        return when (slot.channels?.state?.value) {
            SctpAssociationState.Established,
            SctpAssociationState.ShutdownPending,
            SctpAssociationState.ShutdownSent,
            SctpAssociationState.ShutdownReceived,
            SctpAssociationState.ShutdownAckSent,
            -> true
            else -> false
        }
    }

    override fun isOver(): Boolean = (farewell as? Farewell.Transport)?.flushed == true && gatherer.isOver

    private var last: PeerConnectionState = PeerConnectionState.Closed(Side.Here)

    override fun failed(cause: Throwable) {
        last = PeerConnectionState.Failed(PeerConnectionFailureReason.Internal(cause))
    }

    override fun closingFailed(cause: Throwable) = events.onDiagnostic(SessionDiagnostic.InternalFailure(cause))

    override fun release() {
        try {
            slot.release(network.now())
        } finally {
            try {
                gatherer.release()
            } finally {
                tellOver(Remaining.Nothing)
            }
        }
    }

    private enum class Told { NotYet, Over }

    private var told = Told.NotYet

    private fun tellOver(remaining: Remaining) {
        if (told == Told.Over) return
        told = Told.Over
        events.onOver((verdict as? Verdict.Final)?.end ?: last.end(), remaining)
    }

    private companion object {
        // The two names the layers above ICE know each other by, whatever pair carries them (documentation addresses, RFC 5737).
        val LOCAL = PeerKey.v4(9, 0xC0000201L)
        val PEER = PeerKey.v4(9, 0xC0000202L)

        /** IPv6, UDP and a DTLS 1.2 record: never too little. The data channels are not flushed without a pair, so it is not used. */
        val UNKNOWN_PATH = SctpPathShape(PathAddressFamily.Ipv6, PathOverheadBytes(40 + 8 + 37))

        /** For a server to take a relay back, one repetition included. */
        val RELAYS_RETURN = 2.seconds
    }
}

package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.DtlsCertificate
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.ice.DataCarrier
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.GatheredCandidate
import com.ditchoom.webrtc.ice.GatheringRound
import com.ditchoom.webrtc.ice.GatheringSink
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidateLine
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceGatherer
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceGeneration
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IceOutput
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopEnding
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.TurnPermissionRefusal
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.ice.asNetworkRefusal
import com.ditchoom.webrtc.ice.carrier
import com.ditchoom.webrtc.ice.ridesOneOf
import com.ditchoom.webrtc.sctp.ErrorDetectionMethodId
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathMtuPolicy
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpFailureReason
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import com.ditchoom.webrtc.sctp.datachannel.ChannelArrivals
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sctp.datachannel.SctpRole
import kotlin.time.Duration

/** What a [SessionMachine] tells the peer connection, on the loop. None of it may block. */
internal interface SessionEvents : ChannelArrivals {
    fun onState(state: PeerConnectionState)

    fun onGathered(candidate: GatheredCandidate)

    /** The generation of [ufrag] gets no more of them. */
    fun onGathered(ufrag: Ufrag)

    fun onDiagnostic(diagnostic: SessionDiagnostic)

    /** The peer is verified and [channels] can be opened. */
    fun onChannels(channels: DataChannelMachine)

    /** The session is over, and what waits for data channels waits in vain: [end] says why. Not told after [onChannels]. */
    fun onNoChannels(end: ConnectionEnd)

    /** What [SessionMachine.refuse] began is done. */
    fun onRefused()

    /** The session has ended, in the state [last]; [remaining] says what of it is still running. Told once. */
    fun onOver(
        last: PeerConnectionState,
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
    private val events: SessionEvents,
) : DatagramMachine,
    GatheringSink,
    LoopEnding {
    /** What ended the session for good. ICE failures are not here: another generation mends them. */
    private sealed interface Verdict {
        data object None : Verdict

        class Final(
            val state: PeerConnectionState,
        ) : Verdict
    }

    private sealed interface Farewell {
        data object NotYet : Farewell

        /** The association is shutting down (RFC 4960 section 9.2). */
        data object Association : Farewell

        /** DTLS and the relays say goodbye; [flushed] when their words have left the machine. */
        class Transport(
            var flushed: Boolean = false,
        ) : Farewell
    }

    private enum class Association { NotUp, Handshaking, Up }

    /** A description that asks for another association than there is ends the one there is, in these steps, and then the session. */
    private sealed interface Refusal {
        data object None : Refusal

        /** The association says goodbye, for as long as it takes but not beyond [until]. */
        class Closing(
            val reason: DtlsFailureReason,
            val until: Nanos,
        ) : Refusal

        /** DTLS says goodbye, in one flush. */
        class Leaving(
            val reason: DtlsFailureReason,
        ) : Refusal

        data object Over : Refusal
    }

    private val slot = SecuredSlot(LOCAL, PEER, certificate, dtlsConfig) { _, dtlsRole -> openChannels(dtlsRole) }
    private val ice = IceMachine(IceAgent(role, config.iceConfig, generation), slot, LOCAL, PEER)
    private val gatherer = IceGatherer(network, ice, config.iceConfig.bufferFactory, this, fragmentation())
    private val dataPath = DataPathFold()
    private var peerLimit: PeerMessageLimit = PeerMessageLimit.NotYetNegotiated
    private var association = Association.NotUp
    private var verdict: Verdict = Verdict.None
    private var refusal: Refusal = Refusal.None
    private var farewell: Farewell = Farewell.NotYet
    private var published: PeerConnectionState = PeerConnectionState.New

    val agent: IceMachine get() = ice

    val gathering: IceGatherer get() = gatherer

    /** Only an association that measures its path keeps to what it has measured; one that assumes a size needs the routers' help. */
    private fun fragmentation(): EndFragmentation =
        when (config.sctpConfig.pathMtu) {
            PathMtuPolicy.Fixed -> EndFragmentation.Allowed
            is PathMtuPolicy.Discover -> EndFragmentation.Forbidden
        }

    /** Why the data channels are over, asked by them while they end. */
    private fun end(): ConnectionEnd {
        val ended = verdict
        val stage = slot.stage
        return when {
            ended is Verdict.Final -> ended.state.end()
            stage is SecuredSlot.Stage.Failed -> ConnectionEnd.Failed(PeerConnectionFailureReason.Dtls(stage.reason))
            else -> ConnectionEnd.Closed
        }
    }

    private fun openChannels(role: DtlsRole): DataChannelMachine {
        val channels =
            DataChannelMachine(
                LOCAL,
                PEER,
                path = {
                    when (val carrier = ice.path.carrier) {
                        DataCarrier.None -> UNKNOWN_PATH
                        is DataCarrier.Riding -> pathShapeOf(carrier.pair)
                    }
                },
                role = if (role == DtlsRole.Client) SctpRole.Client else SctpRole.Server,
                arrivals = events,
                config = config.sctpConfig,
                // Every packet has passed the record layer's authentication, which is what RFC 9653 section 6 asks of a lower layer.
                errorDetection = TransportErrorDetection.Provided(ErrorDetectionMethodId.ZeroChecksum),
                whyEnded = { PeerConnectionClosedException(end()) },
                wake = network::wake,
            )
        channels.setPeerMessageLimit(peerLimit)
        events.onChannels(channels)
        return channels
    }

    // ------------------------------------------------------------------------------------------------ commands

    fun secure(
        role: DtlsRole,
        promised: PromisedFingerprints,
    ) = slot.secure(role, promised)

    /** Whether the handshake with the peer has completed. */
    val hasAssociation: Boolean get() = slot.hasAssociation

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
        gatherer.restart(host, now, generation)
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

    /** Whether a restart would help now that the host has [interfaces]: the pair stands on none of them, or ICE has failed. */
    fun wantsRestart(interfaces: List<LocalInterface>): Boolean =
        verdict == Verdict.None && (ice.state is IceConnectionState.Failed || !ice.path.ridesOneOf(interfaces))

    /**
     * A description asks for another association than there is. The one there is is closed as [begin] closes it, within the same time, and
     * then the session has failed for [reason]: from then on nothing is read from it or written to it ([SessionEvents.onRefused]).
     */
    fun refuse(
        reason: DtlsFailureReason,
        now: Nanos,
    ) {
        slot.channels?.shutdown()
        refusal = Refusal.Closing(reason, Nanos(now.raw + budget.inWholeNanoseconds))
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
                conclude(PeerConnectionState.Failed(PeerConnectionFailureReason.Dtls(r.reason)))
                events.onRefused()
                return DatagramWake.Idle
            }
        }
    }

    /** The first verdict stands. */
    private fun conclude(state: PeerConnectionState) {
        if (verdict == Verdict.None) {
            verdict = Verdict.Final(state)
            if (association == Association.NotUp) events.onNoChannels(state.end())
        }
        derive()
    }

    // ------------------------------------------------------------------------------------------------ gathering

    override fun onGathered(gathered: GatheredCandidate) = events.onGathered(gathered)

    override fun onGathered(ufrag: Ufrag) = events.onGathered(ufrag)

    override fun onNotice(notice: IceGatheringNotice) = events.onDiagnostic(SessionDiagnostic.CandidateUnavailable(notice))

    override fun onRelayRefusal(refusal: TurnPermissionRefusal) =
        events.onDiagnostic(SessionDiagnostic.RelayPermissionRefused(refusal.relay, refusal.peer, refusal.error))

    override fun later(command: LoopCommand) = loop.post(command)

    // ------------------------------------------------------------------------------------------------ turns

    override fun onDatagram(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
        now: Nanos,
    ) = gatherer.onDatagram(from, on, payload, mark, now)

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) {
        events.onDiagnostic(SessionDiagnostic.TransmitFailed(why.asNetworkRefusal()))
        gatherer.onPeerRefused(peer, on, why, now)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) = gatherer.onLinkLost(on, why, now)

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val wake = gatherer.onFlush(out, now)
        ice.drain(::onIce)
        if (refusal == Refusal.None) watchAssociation()
        val refused = endRefused(now)
        derive()
        return if (sayGoodbye(now)) DatagramWake.at(now) else wake.earlier(refused)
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
        val state = slot.channels?.state?.value
        when (val stage = slot.stage) {
            is SecuredSlot.Stage.Failed -> return conclude(PeerConnectionState.Failed(PeerConnectionFailureReason.Dtls(stage.reason)))
            SecuredSlot.Stage.Waiting, SecuredSlot.Stage.GivenBack, is SecuredSlot.Stage.Running -> Unit
        }
        when (state) {
            null -> Unit
            SctpAssociationState.Closed ->
                when (association) {
                    Association.NotUp -> Unit
                    Association.Handshaking ->
                        conclude(PeerConnectionState.Failed(PeerConnectionFailureReason.Sctp(SctpFailureReason.HandshakeTimeout)))
                    // The peer ended it. A session that had failed before stays failed, for the reason it had.
                    Association.Up -> conclude(if (published is PeerConnectionState.Failed) published else PeerConnectionState.Closed)
                }
            SctpAssociationState.Established -> association = Association.Up
            else -> if (association == Association.NotUp) association = Association.Handshaking
        }
    }

    /** The connection's state, from what the layers are now. */
    private fun derive() {
        if (told == Told.Over) return // the last state was told with the end
        val ended = verdict
        val iceState = ice.state
        val path = ice.path
        val state =
            when {
                ended is Verdict.Final -> ended.state
                iceState is IceConnectionState.Failed -> PeerConnectionState.Failed(PeerConnectionFailureReason.Ice(iceState.reason))
                association != Association.Up -> PeerConnectionState.Connecting
                path is IcePath.Nominated -> PeerConnectionState.Connected(SelectedPath.Known(path.pair))
                path is IcePath.Restarting -> PeerConnectionState.Restarting(SelectedPath.Known(path.previous))
                else -> PeerConnectionState.Connecting
            }
        if (state != published) {
            published = state
            events.onState(state)
        }
    }

    // ------------------------------------------------------------------------------------------------ ending

    override val budget: Duration get() = config.gracefulShutdownTimeout

    override fun begin(now: Nanos) {
        slot.channels?.shutdown()
        farewell = Farewell.Association
    }

    /** Takes the goodbye one step on after a flush; whether there is something to send at once. */
    private fun sayGoodbye(now: Nanos): Boolean =
        when (val f = farewell) {
            Farewell.NotYet -> false
            Farewell.Association -> {
                val gone = !shuttingDown()
                if (gone) {
                    slot.close(now)
                    gatherer.beginClose()
                    farewell = Farewell.Transport()
                }
                gone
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
                false
            }
        }

    /** Whether the association has a goodbye to finish and a path to say it on. */
    private fun shuttingDown(): Boolean {
        if (ice.path == IcePath.Unnominated) return false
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

    private var last: PeerConnectionState = PeerConnectionState.Closed

    override fun failed(cause: Throwable) {
        last = PeerConnectionState.Failed(PeerConnectionFailureReason.Unknown(cause.toString()))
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
        events.onOver(last, remaining)
    }

    private companion object {
        // The two names the layers above ICE know each other by, whatever pair carries them (documentation addresses, RFC 5737).
        val LOCAL = PeerKey.v4(9, 0xC0000201L)
        val PEER = PeerKey.v4(9, 0xC0000202L)

        /** IPv6, UDP and a DTLS 1.2 record: never too little. The data channels are not flushed without a pair, so it is not used. */
        val UNKNOWN_PATH = SctpPathShape(PathAddressFamily.Ipv6, PathOverheadBytes(40 + 8 + 37))
    }
}

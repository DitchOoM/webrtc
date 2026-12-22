@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc

import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.CandidateParse
import com.ditchoom.webrtc.ice.CandidatePrivacy
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.Driven
import com.ditchoom.webrtc.ice.Foundation
import com.ditchoom.webrtc.ice.GatheredCandidate
import com.ditchoom.webrtc.ice.GatheringRound
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceCandidateLine
import com.ditchoom.webrtc.ice.IceCredentials
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.IcePassword
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.MdnsAdvertisement
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.ice.driveDatagrams
import com.ditchoom.webrtc.ice.resolveHostCandidate
import com.ditchoom.webrtc.sctp.datachannel.Connection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sctp.datachannel.SctpClosedException
import com.ditchoom.webrtc.sdp.AppliedSdpType
import com.ditchoom.webrtc.sdp.DataChannelParameters
import com.ditchoom.webrtc.sdp.DataChannelSection
import com.ditchoom.webrtc.sdp.JsepEvent
import com.ditchoom.webrtc.sdp.JsepOutput
import com.ditchoom.webrtc.sdp.JsepSession
import com.ditchoom.webrtc.sdp.MediaDescription
import com.ditchoom.webrtc.sdp.SdpParseResult
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SessionDescription
import com.ditchoom.webrtc.sdp.SetupRole
import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.sdp.TlsId
import com.ditchoom.webrtc.sdp.TlsIdAttribute
import com.ditchoom.webrtc.sdp.dataChannelSection
import com.ditchoom.webrtc.sdp.fingerprints
import com.ditchoom.webrtc.sdp.icePwd
import com.ditchoom.webrtc.sdp.iceUfrag
import com.ditchoom.webrtc.sdp.maxMessageSizeAttribute
import com.ditchoom.webrtc.sdp.setup
import com.ditchoom.webrtc.sdp.tlsId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The [RtcPeerConnection] this library implements itself, on every target that has UDP.
 *
 * It is the negotiation: descriptions, credentials and candidates, under one mutex. Everything on the wire belongs to one
 * [SessionMachine] on one loop, which this class reaches by posting commands and hears from through [SessionEvents]. The loop is the
 * session's only coroutine of any length; the others wait for something outside it (a gathering plan, a name lookup, the
 * application's network monitor).
 *
 * The offerer is ICE-controlling (RFC 8445 section 6.1.1). The DTLS role, and with it the SCTP role, follows `a=setup` (RFC 8842).
 *
 * Cancelling [scope] ends the session as [close] does: the peer is told, within [PeerConnectionConfig.gracefulShutdownTimeout].
 *
 * @param network where ends are opened and what the session waits on; also its clock.
 * @param gathering which ends, asked once per ICE generation.
 * @param dtls the certificate this session presents. One per connection.
 */
@OptIn(ExternalRtcPeerConnectionImplementation::class)
public class NativePeerConnection(
    private val scope: CoroutineScope,
    private val network: IceNetwork,
    private val gathering: IceGatheringPolicy,
    private val dtls: PureKotlinDtls = PureKotlinDtls(),
    private val config: PeerConnectionConfig = PeerConnectionConfig(),
) : RtcPeerConnection {
    /** The part of the session that is on the wire. */
    private sealed interface Wire {
        data object NotStarted : Wire

        class Started(
            val machine: SessionMachine,
            val loop: DatagramLoop,
        ) : Wire
    }

    /** What became of the data channels. */
    private sealed interface ChannelsUp {
        class Open(
            val machine: DataChannelMachine,
        ) : ChannelsUp

        /** The session ended before its peer was verified. */
        data object Never : ChannelsUp
    }

    /** The DTLS role, once a description has settled it; it holds for the association's life (RFC 8842 section 5.5). */
    private sealed interface Role {
        data object Open : Role

        class Pinned(
            val role: DtlsRole,
        ) : Role
    }

    private val jsep = JsepSession()
    private val negotiationLock = Mutex()

    /** This session's `a=tls-id` (RFC 8842 section 5.3), the same in every description: a changed one asks for a new association. */
    private val localTlsId: TlsId = TlsId.fresh()

    private val _connectionState = MutableStateFlow<PeerConnectionState>(PeerConnectionState.New)
    override val connectionState: StateFlow<PeerConnectionState> get() = _connectionState

    private val _signalingState = MutableStateFlow<SignalingState>(SignalingState.Stable)
    override val signalingState: StateFlow<SignalingState> get() = _signalingState

    private val _peerMessageLimit = MutableStateFlow<PeerMessageLimit>(PeerMessageLimit.NotYetNegotiated)

    /**
     * The largest data-channel message the peer will accept, as read from the `a=max-message-size`
     * (RFC 8841 §6) of the **data-channel section** of the last remote description applied — never from
     * whichever section happened to be first (see [SessionDescription.dataChannelSection]).
     *
     * A `StateFlow` rather than a value because it genuinely has a lifetime: it is
     * [PeerMessageLimit.NotYetNegotiated] until a remote description lands, and a renegotiation may
     * restate it. Published because an application that batches has to size its messages against it, and
     * the alternative — discovering the ceiling by having a send refused — is a worse way to learn a
     * number the peer wrote down in the offer.
     *
     * It stays [PeerMessageLimit.NotYetNegotiated] for a remote description carrying no data-channel
     * section at all. That is not the same as a section that omitted the attribute (which is
     * [PeerMessageLimit.AssumedDefault], RFC 8831 §6.6): a default is a default *of* an association, and
     * a description with no `m=application` is not negotiating one.
     */
    public val peerMessageLimit: StateFlow<PeerMessageLimit> get() = _peerMessageLimit

    private val gathered = Channel<GatheredCandidate>(Channel.UNLIMITED)
    private val localCandidateChannel = Channel<String>(Channel.UNLIMITED)
    override val localIceCandidates: Flow<String> get() = localCandidateChannel.receiveAsFlow()

    // The opaque foundations a session with names publishes (see [publishedFoundationFor]).
    private val publishedFoundations = HashMap<Foundation, Foundation>()

    private val channelsUp = CompletableDeferred<ChannelsUp>()
    private val ended = CompletableDeferred<Remaining>()

    override val incomingDataChannels: Flow<Connection<DataChannelPayload>> =
        flow {
            when (val up = channelsUp.await()) {
                ChannelsUp.Never -> Unit
                is ChannelsUp.Open ->
                    while (true) {
                        val channel =
                            try {
                                up.machine.acceptBidirectional()
                            } catch (_: ClosedReceiveChannelException) {
                                break // the association is gone, and no more channels come
                            }
                        emit(channel)
                    }
            }
        }

    private val renegotiationChannel = Channel<Unit>(Channel.CONFLATED)
    override val renegotiationNeeded: Flow<Unit> get() = renegotiationChannel.receiveAsFlow()

    // Buffered from the start, so that nothing said during the first negotiation is missed; bounded, because the peer can cause them.
    private val diagnosticChannel = Channel<SessionDiagnostic>(DIAGNOSTIC_BUFFER, BufferOverflow.DROP_OLDEST)
    override val diagnostics: Flow<SessionDiagnostic> get() = diagnosticChannel.receiveAsFlow()

    private fun report(diagnostic: SessionDiagnostic) {
        diagnosticChannel.trySend(diagnostic)
    }

    // Channels asked for before the peer was verified, in the order they were asked for.
    private val pendingChannels = Channel<PendingChannel>(Channel.UNLIMITED)

    // Negotiation state: touched only under [negotiationLock].
    private var wire: Wire = Wire.NotStarted
    private var role: Role = Role.Open
    private val pendingRemoteCandidates = mutableListOf<TrickledCandidate>()
    private var closed = false
    private var negotiationIntent: NegotiationIntent = NegotiationIntent.Fresh
    private var remoteSetup: RemoteSetup = RemoteSetup.NotDeclared
    private var remoteFingerprint: PromisedFingerprint = PromisedFingerprint.Missing
    private var remoteIceCredentials: RemoteIceCredentials = RemoteIceCredentials.NotReceived
    private var remoteTlsId: RemoteTlsId = RemoteTlsId.NotDeclared

    // ------------------------------------------------------------------------------------------------ the wire

    private val events =
        object : SessionEvents {
            override fun onState(state: PeerConnectionState) {
                _connectionState.value = state
            }

            override fun onGathered(candidate: GatheredCandidate) {
                gathered.trySend(candidate)
            }

            override fun onDiagnostic(diagnostic: SessionDiagnostic) = report(diagnostic)

            override fun onChannels(channels: DataChannelMachine) {
                channelsUp.complete(ChannelsUp.Open(channels))
            }

            override fun onOver(
                last: PeerConnectionState,
                remaining: Remaining,
            ) {
                over(last)
                ended.complete(remaining)
            }
        }

    /** Nothing more happens in this session: whoever waits for something from it is told. */
    private fun over(last: PeerConnectionState) {
        channelsUp.complete(ChannelsUp.Never)
        gathered.close()
        localCandidateChannel.close()
        pendingChannels.close()
        while (true) (pendingChannels.tryReceive().getOrNull() ?: break).fail(SctpClosedException(null))
        _connectionState.value = last
    }

    /** Runs [action] on the loop and waits for its answer. @throws SctpClosedException when the loop has ended. */
    private suspend fun <T> Wire.Started.onLoop(action: SessionMachine.(DatagramHost, Nanos) -> T): T {
        val done = CompletableDeferred<T>()
        loop.post(
            object : LoopCommand {
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) {
                    // What goes wrong belongs to whoever asked, not to the loop.
                    done.completeWith(runCatching { machine.action(host, now) })
                }

                override fun ended() {
                    done.completeExceptionally(SctpClosedException(null))
                }
            },
        )
        return done.await()
    }

    /** Runs [action] on the loop after what was posted before it; nothing when the loop has ended. */
    private fun Wire.Started.post(action: SessionMachine.() -> Unit) = loop.post(LoopCommand { _, _ -> machine.action() })

    private fun start(role: IceRole): Wire.Started {
        when (val w = wire) {
            is Wire.Started -> return w
            Wire.NotStarted -> Unit
        }
        if (closed) throw SctpClosedException(null)
        val port = network.enter()
        lateinit var machine: SessionMachine
        _connectionState.value = PeerConnectionState.Connecting
        val loop =
            driveDatagrams(scope, port, config.iceConfig.bufferFactory) { loop ->
                machine = SessionMachine(port, loop, role, config, dtls, events)
                Driven(machine, machine)
            }
        val started = Wire.Started(machine, loop)
        wire = started
        gather(started)
        scope.launch { for (candidate in gathered) signal(candidate) }
        scope.launch { bindPendingChannels() }
        when (val policy = config.iceRestartPolicy) {
            IceRestartPolicy.Manual -> Unit
            is IceRestartPolicy.OnNetworkChange -> scope.launch { watchNetwork(started, policy.monitor) }
        }
        for (trickled in pendingRemoteCandidates) addRemoteCandidateLine(started, trickled)
        pendingRemoteCandidates.clear()
        return started
    }

    /** Asks for a plan and has it carried out, for the ICE generation that is current when this is called. */
    private fun gather(session: Wire.Started) {
        val round = CompletableDeferred<GatheringRound>()
        session.post { round.complete(gathering.round) }
        scope.launch {
            val plan =
                try {
                    gathering.plan()
                } catch (e: CancellationException) {
                    throw e
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    // The application's code: its failure is this generation's candidates, not the application's scope.
                    report(SessionDiagnostic.GatheringFailed(e))
                    val unanswered = round.await()
                    session.post { gathering.gatherNothing(unanswered) }
                    return@launch
                }
            val asked = round.await()
            session.loop.post(LoopCommand { host, _ -> session.machine.gathering.gather(plan, asked, host) })
        }
    }

    private suspend fun bindPendingChannels() {
        when (val up = channelsUp.await()) {
            ChannelsUp.Never -> Unit
            is ChannelsUp.Open -> for (pending in pendingChannels) pending.bind(up.machine)
        }
    }

    // ------------------------------------------------------------------------------------------------ RtcPeerConnection

    override suspend fun createOffer(): String =
        negotiationLock.withLock {
            val session = start(IceRole.Controlling)
            val credentials =
                when (negotiationIntent) {
                    NegotiationIntent.Fresh -> session.onLoop { _, _ -> agent.localCredentials }
                    NegotiationIntent.IceRestart -> restart(session)
                }
            // A restart offers `actpass` again: the DTLS association goes on, as the unchanged fingerprint says (RFC 8842 section 5.5).
            jsep.createOffer(localParams(credentials, SetupRole.ActPass)).toText()
        }

    override suspend fun createAnswer(): String =
        negotiationLock.withLock {
            val session = start(IceRole.Controlled)
            // The answerer chooses the a=setup that complements the offer's (RFC 8842 §5.1.2): an
            // actpass/passive offer → we are active (DTLS/SCTP client); an active offer → we are passive
            // (server). The chosen setup goes into the answer AND fixes our role.
            //
            // …with one exception, which only a SUBSEQUENT offer can reach: `actpass` leaves the choice to
            // the answerer, and once this association has pinned a role there is no choice left to make.
            // RFC 8842 §5.5 has an offerer that wants to keep its DTLS association re-offer `actpass` —
            // continuity is signaled by the UNCHANGED fingerprint, not by the setup value (it is exactly
            // what our own [createOffer] does) — so re-running the initial-offer rule on one would answer
            // `active` and claim a role the association already gave away, which [resolveRole] then
            // (correctly) refuses as a role change. RFC 8445 §9 is explicit that an ICE restart does not
            // redetermine roles; keeping ours is what makes a PEER-INITIATED restart answerable at all.
            // An offer that explicitly declares `active`/`passive` is untouched by this — that peer is
            // asking for a specific role rather than leaving it open, and a flip there is still refused.
            val ourSetup =
                when (val declared = remoteSetup) {
                    is RemoteSetup.Declared ->
                        when (declared.role) {
                            SetupRole.Active -> SetupRole.Passive
                            SetupRole.Passive -> SetupRole.Active
                            SetupRole.ActPass -> pinnedSetup() ?: SetupRole.Active
                            // `holdconn` names an offerer that has not chosen yet (RFC 4145 §4); there is
                            // nothing to complement, so it falls to the same default an undeclared setup does.
                            SetupRole.HoldConn -> SetupRole.Active
                        }
                    RemoteSetup.NotDeclared -> SetupRole.Active
                }
            val credentials = session.onLoop { _, _ -> agent.localCredentials }
            val answer = jsep.createAnswer(localParams(credentials, ourSetup)).toText()
            pinRole(if (ourSetup == SetupRole.Active) DtlsRole.Client else DtlsRole.Server)
            answer
        }

    override suspend fun restartIce(): Unit = negotiationLock.withLock { requestIceRestart() }

    /**
     * Swaps the ICE generation and gathers for the new one; the answer is its credentials, for the description about to be made.
     * Both ways into a restart come here: our own [restartIce] and an offer in which the peer has restarted.
     */
    private suspend fun restart(session: Wire.Started): IceCredentials {
        negotiationIntent = NegotiationIntent.Fresh
        val credentials = session.onLoop { host, now -> restart(host, now) }
        gather(session)
        return credentials
    }

    override suspend fun setLocalDescription(
        type: SdpType,
        sdp: String,
    ): Unit =
        negotiationLock.withLock {
            val applied = AppliedSdpType.of(type)
            if (applied == null) {
                applyJsep(JsepEvent.SetLocalDescription.Rollback)
                // The offer that is rolled back may have advertised a new ICE generation, which goes with it.
                (wire as? Wire.Started)?.onLoop { host, now -> gathering.rollback(host, now) }
            } else {
                applyJsep(JsepEvent.SetLocalDescription.Apply(applied, parseOrThrow(sdp)))
            }
        }

    override suspend fun setRemoteDescription(
        type: SdpType,
        sdp: String,
    ): Unit =
        negotiationLock.withLock {
            val applied = AppliedSdpType.of(type)
            if (applied == null) {
                applyJsep(JsepEvent.SetRemoteDescription.Rollback)
            } else {
                val description = parseOrThrow(sdp) // before anything is started
                if (applied == AppliedSdpType.Offer) start(IceRole.Controlled)
                applyJsep(JsepEvent.SetRemoteDescription.Apply(applied, description))
                ingestRemote(applied, description)
                // The answer names the peer's role, and ours is the other one.
                if (applied == AppliedSdpType.Answer) pinRole(if (remoteSetupIsActive()) DtlsRole.Server else DtlsRole.Client)
            }
        }

    private fun remoteSetupIsActive(): Boolean =
        when (val declared = remoteSetup) {
            is RemoteSetup.Declared -> declared.role == SetupRole.Active
            RemoteSetup.NotDeclared -> false
        }

    /** The `a=setup` value of the role this association already has; none before the first negotiation. */
    private fun pinnedSetup(): SetupRole? =
        when (val r = role) {
            Role.Open -> null
            is Role.Pinned -> if (r.role == DtlsRole.Client) SetupRole.Active else SetupRole.Passive
        }

    /**
     * Settles our DTLS role, and with it starts the secured half of the session. The first role stands: a later description that
     * implies the other one asks for a new association, which this session refuses (RFC 8842 section 5.5).
     */
    private suspend fun pinRole(wanted: DtlsRole) {
        val session = wire as? Wire.Started ?: return
        when (val r = role) {
            Role.Open -> {
                role = Role.Pinned(wanted)
                val promised = remoteFingerprint
                session.post { secure(wanted, promised) }
            }
            is Role.Pinned -> if (r.role != wanted) refuse(DtlsFailureReason.RoleChangeOnRenegotiation)
        }
    }

    private suspend fun refuse(reason: DtlsFailureReason) {
        (wire as? Wire.Started)?.onLoop { _, _ -> fail(PeerConnectionFailureReason.Dtls(reason)) }
    }

    override suspend fun addIceCandidate(
        candidate: String,
        generation: CandidateGeneration,
    ): Unit =
        negotiationLock.withLock {
            val trickled = TrickledCandidate(candidate, generation)
            when (val w = wire) {
                Wire.NotStarted -> pendingRemoteCandidates += trickled
                is Wire.Started -> addRemoteCandidateLine(w, trickled)
            }
        }

    /** Gives the agent a remote candidate, after looking its name up if it has one. A line that cannot be read is ignored. */
    private fun addRemoteCandidateLine(
        session: Wire.Started,
        trickled: TrickledCandidate,
    ) {
        when (val parsed = IceCandidateLine.parseLine(trickled.line)) {
            is CandidateParse.Parsed -> {
                val generation = generationOf(trickled.generation, parsed.generation)
                session.post { agent.addRemoteCandidate(parsed.candidate, generation) }
            }
            is CandidateParse.MdnsHost -> {
                val generation = generationOf(trickled.generation, parsed.generation)
                scope.launch {
                    config.mdnsResolver.resolveHostCandidate(parsed)?.let { session.post { agent.addRemoteCandidate(it, generation) } }
                }
            }
            CandidateParse.Reject -> Unit
        }
    }

    /**
     * Which ICE generation a trickled candidate belongs to, given what the caller said and what the line
     * said (RFC 8838 §3.1).
     *
     * The caller wins when it named one: an explicit argument is the W3C `usernameFragment`, supplied by
     * an application that knows which description the candidate arrived with, while the line's `ufrag` is
     * whatever the *peer* chose to write. When the caller says nothing, the line is believed — that is
     * how a libwebrtc peer's tag is honoured without every application having to unpack it. Under
     * [TrickleGenerationPolicy.Untagged] neither is believed and every candidate lands in the current
     * generation, which is precisely the pre-tag behaviour.
     */
    private fun generationOf(
        explicit: CandidateGeneration,
        onTheLine: CandidateGeneration,
    ): CandidateGeneration =
        when (config.trickleGeneration) {
            TrickleGenerationPolicy.Untagged -> CandidateGeneration.Untagged
            TrickleGenerationPolicy.Tagged ->
                when (explicit) {
                    is CandidateGeneration.Tagged -> explicit
                    CandidateGeneration.Untagged -> onTheLine
                }
        }

    /** Whether one of our candidates goes to the peer, and how much it says. */
    private sealed interface Publication {
        class Send(
            val privacy: CandidatePrivacy,
        ) : Publication

        /** Names are on and this address has none. It is not published in the clear instead. */
        class Withhold(
            val why: MdnsDeclineReason,
        ) : Publication
    }

    private suspend fun signal(gathered: GatheredCandidate) {
        when (val publication = publicationOf(gathered)) {
            is Publication.Send -> {
                val line = IceCandidateLine.format(gathered.candidate, localGenerationOf(gathered.ufrag), publication.privacy)
                localCandidateChannel.trySend(line)
            }
            is Publication.Withhold -> {
                val notice = IceGatheringNotice.HostNameUnavailable(gathered.candidate.address, publication.why)
                report(SessionDiagnostic.CandidateUnavailable(notice))
            }
        }
    }

    /**
     * How a candidate of ours is written (RFC 8828). Its name is answered for before the line exists, because the peer may ask the
     * moment it reads it.
     */
    private suspend fun publicationOf(gathered: GatheredCandidate): Publication =
        when (val policy = config.mdnsAdvertising) {
            MdnsAdvertisePolicy.Disabled ->
                Publication.Send(
                    when (gathered.offer) {
                        CandidateOffer.All -> CandidatePrivacy.Disclosed
                        CandidateOffer.RelayedOnly -> CandidatePrivacy.RelatedHidden
                    },
                )
            is MdnsAdvertisePolicy.Advertise -> {
                val candidate = gathered.candidate
                val foundation = publishedFoundationFor(candidate.foundation)
                when (candidate) {
                    is IceCandidate.Host ->
                        when (val advertisement = policy.advertiser.advertise(candidate.address.ip)) {
                            is MdnsAdvertisement.Advertised ->
                                Publication.Send(CandidatePrivacy.Obfuscated(advertisement.name, foundation))
                            is MdnsAdvertisement.Declined -> Publication.Withhold(advertisement.reason)
                        }
                    // Public by nature, but for the local address they were learned from.
                    is IceCandidate.ServerReflexive,
                    is IceCandidate.PeerReflexive,
                    is IceCandidate.Relayed,
                    -> Publication.Send(CandidatePrivacy.Redacted(foundation))
                }
            }
        }

    /**
     * The opaque token published in place of a candidate's real [foundation], which this stack derives from
     * the base IP (`host:192.168.7.31:-:udp`) and would otherwise spell the private address out in field 1
     * of a line whose address field we just took such trouble to hide.
     *
     * A fresh random token **per distinct foundation, per session** — not a hash of the real one. A hash
     * would be invertible by dictionary: the space of private IPv4 addresses is small enough to enumerate,
     * so an observer who recognised the construction could recover the address the name exists to hide.
     * A random token discloses nothing at all, while preserving the only property a foundation carries on
     * the wire (RFC 8445 §5.1.1.3): two candidates share one iff they share a base, type, server and
     * transport — which is exactly what a per-foundation map preserves.
     *
     * Reached only from the one coroutine that signals candidates, so the map needs no synchronization.
     */
    private fun publishedFoundationFor(foundation: Foundation): Foundation =
        publishedFoundations.getOrPut(foundation) {
            val token = SystemEntropy.shared.nextLong().toULong()
            Foundation(token.toString(FOUNDATION_RADIX).padStart(FOUNDATION_DIGITS, '0'))
        }

    /** How this session signals its own candidates: stamped with the generation that gathered them, or bare. */
    private fun localGenerationOf(ufrag: Ufrag): CandidateGeneration =
        when (config.trickleGeneration) {
            TrickleGenerationPolicy.Tagged -> CandidateGeneration.Tagged(ufrag)
            TrickleGenerationPolicy.Untagged -> CandidateGeneration.Untagged
        }

    override suspend fun createDataChannel(config: DataChannelConfig): Connection<DataChannelPayload> {
        if (channelsUp.isCompleted) {
            return when (val up = channelsUp.await()) {
                is ChannelsUp.Open -> up.machine.open(config)
                ChannelsUp.Never -> throw SctpClosedException(null)
            }
        }
        // Nothing can carry it yet: what comes back stands for the channel and becomes it when the peer is verified.
        val pending = PendingChannel(config)
        if (pendingChannels.trySend(pending).isFailure) throw SctpClosedException(null)
        return pending
    }

    override suspend fun close(): Unit =
        negotiationLock.withLock {
            if (closed) return@withLock
            closed = true
            jsep.handle(JsepEvent.Close, JSEP_TIME)
            when (val w = wire) {
                Wire.NotStarted -> {
                    dtls.take().close()
                    over(PeerConnectionState.Closed)
                }
                is Wire.Started -> {
                    w.loop.stop()
                    // Relays a server is slow to take back are not the application's to wait for.
                    when (ended.await()) {
                        Remaining.Nothing -> w.loop.join()
                        Remaining.RelaysReturning -> Unit
                    }
                }
            }
            _connectionState.value = PeerConnectionState.Closed
        }

    /**
     * Asks for a restart when the pair in use stands on no interface that is left, or when ICE has failed already. Any other change
     * only brings the next consent check forward: a signal from the system is a hint and ends nothing.
     *
     * The monitor is the application's. When it throws, watching stops and the session goes on as under [IceRestartPolicy.Manual].
     */
    private suspend fun watchNetwork(
        session: Wire.Started,
        monitor: NetworkMonitor,
    ) {
        try {
            coroutineScope {
                launch { monitor.probeFailures.collect { report(SessionDiagnostic.InterfaceProbeFailed(it)) } }
                monitor.changes.collect { interfaces ->
                    val wanted =
                        session.onLoop { _, _ ->
                            agent.hintNetworkChanged()
                            wantsRestart(interfaces)
                        }
                    if (wanted) negotiationLock.withLock { requestIceRestart() }
                }
                coroutineContext.cancelChildren()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SctpClosedException) {
            return // the session is over
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Throwable,
        ) {
            report(SessionDiagnostic.NetworkWatcherStopped(failure))
        }
    }

    /** The next offer restarts ICE, and the application is told that one is owed: only it can carry the descriptions. */
    private fun requestIceRestart() {
        negotiationIntent = NegotiationIntent.IceRestart
        renegotiationChannel.trySend(Unit)
    }

    // ------------------------------------------------------------------------------------------------ descriptions

    // Apply a JSEP event; a rejected transition is a signaling-API misuse (W3C throws InvalidStateError),
    // modeled as an IllegalStateException carrying the typed JsepError — not a transport failure. The
    // signaling state flow is updated on every accepted change.
    private fun applyJsep(event: JsepEvent) {
        for (output in jsep.handle(event, JSEP_TIME)) {
            when (output) {
                is JsepOutput.Rejected -> throw JsepStateException(output.error)
                is JsepOutput.SignalingStateChanged -> _signalingState.value = output.to
                is JsepOutput.DescriptionApplied -> Unit
            }
        }
    }

    /** Takes the peer's credentials, role, fingerprint, limits and candidates out of its description. */
    private suspend fun ingestRemote(
        type: AppliedSdpType,
        description: SessionDescription,
    ) {
        val session = start(IceRole.Controlling)
        val media = description.mediaDescriptions.firstOrNull()
        val ufrag = media?.iceUfrag() ?: description.iceUfrag()
        val pwd = media?.icePwd() ?: description.icePwd()
        if (ufrag != null && pwd != null) {
            val incoming = IceCredentials(Ufrag(ufrag), IcePassword(pwd))
            // The peer restarted ICE (RFC 8445 section 9), and so do we: our answer carries new credentials.
            if (type == AppliedSdpType.Offer && peerRestarted(incoming)) restart(session)
            remoteIceCredentials = RemoteIceCredentials.Received(incoming)
            session.post { agent.setRemoteCredentials(incoming) }
        }
        val setup = media?.setup() ?: description.setup()
        if (setup != null) remoteSetup = RemoteSetup.Declared(setup)
        // From the media section or inherited from the session (RFC 8122 section 5). A peer has one certificate; its first line counts.
        val fingerprint =
            (media?.fingerprints() ?: emptyList()).firstOrNull() ?: description.fingerprints().firstOrNull()
        if (fingerprint != null) remoteFingerprint = PromisedFingerprint.of(fingerprint)
        honorTlsId(media, description)
        honorPeerMessageLimit(description, session)
        // A candidate inside a description belongs to that description's generation, whatever its line says.
        val generation = if (ufrag == null) CandidateGeneration.Untagged else CandidateGeneration.Tagged(Ufrag(ufrag))
        media?.candidates()?.forEach { line -> addRemoteCandidateLine(session, TrickledCandidate(line, generation)) }
    }

    /**
     * Reads the peer's `a=max-message-size` (RFC 8841 section 6) from the data channel section, which is not always the first one. A
     * description without such a section says nothing about the association and changes nothing.
     */
    private fun honorPeerMessageLimit(
        description: SessionDescription,
        session: Wire.Started,
    ) {
        when (val section = description.dataChannelSection()) {
            DataChannelSection.Absent -> Unit
            is DataChannelSection.Present -> {
                val limit = section.media.maxMessageSizeAttribute().asPeerMessageLimit()
                _peerMessageLimit.value = limit
                session.post { setPeerMessageLimit(limit) }
            }
        }
    }

    /**
     * Compares the peer's `a=tls-id` (RFC 8842 section 5.3) with the one it gave before. A changed one asks for a new DTLS association
     * and is refused once this one has begun. An absent or unreadable one says nothing, and the unchanged fingerprint speaks.
     */
    private suspend fun honorTlsId(
        media: MediaDescription?,
        description: SessionDescription,
    ) {
        val declared =
            when (val inMedia = media?.tlsId()) {
                null, TlsIdAttribute.Absent -> description.tlsId()
                is TlsIdAttribute.Present, is TlsIdAttribute.Malformed -> inMedia
            }
        val incoming =
            when (declared) {
                TlsIdAttribute.Absent, is TlsIdAttribute.Malformed -> return
                is TlsIdAttribute.Present -> declared.tlsId
            }
        val known = remoteTlsId
        when {
            known is RemoteTlsId.Declared && known.tlsId == incoming -> Unit
            known is RemoteTlsId.Declared && role is Role.Pinned -> refuse(DtlsFailureReason.NewAssociationRequested)
            else -> remoteTlsId = RemoteTlsId.Declared(incoming)
        }
    }

    /**
     * Whether [incoming] announces the peer's own ICE restart. RFC 8445 §9 requires a restarting agent to
     * change **both** the ufrag and the password, so both changing is the signal — and requiring both is
     * what keeps a re-signaled description that merely repeats one of them from being mistaken for one.
     * Nothing to compare against before the first description, which is a first negotiation, not a restart.
     *
     * Only ever asked of a remote **offer**. An answer to *our* restart offer necessarily carries new
     * credentials — that is how the peer completes the restart we asked for — so treating that as an
     * independent peer-initiated restart makes the two sides restart each other forever, each new
     * generation provoking the next.
     */
    private fun peerRestarted(incoming: IceCredentials): Boolean =
        when (val known = remoteIceCredentials) {
            RemoteIceCredentials.NotReceived -> false
            is RemoteIceCredentials.Received ->
                known.credentials.ufrag != incoming.ufrag && known.credentials.password != incoming.password
        }

    private fun localParams(
        credentials: IceCredentials,
        setup: SetupRole,
    ): DataChannelParameters =
        DataChannelParameters(
            iceUfrag = credentials.ufrag.value,
            icePwd = credentials.password.value,
            fingerprint = dtls.localFingerprint,
            setup = setup,
            mid = config.dataChannelMid,
            // The limit advertised is the one reassembly enforces (RFC 8841 section 6).
            maxMessageSize = advertisedMaxMessageSize(config.sctpConfig.receiveMessageLimit),
            tlsId = localTlsId,
        )

    private fun parseOrThrow(sdp: String): SessionDescription =
        when (val result = SessionDescription.parseText(sdp)) {
            is SdpParseResult.Success -> result.description
            is SdpParseResult.Reject -> throw SdpFormatException(result.reason)
        }

    /** The peer's `a=setup` (RFC 8842), once it has actually declared one. */
    private sealed interface RemoteSetup {
        data object NotDeclared : RemoteSetup

        data class Declared(
            val role: SetupRole,
        ) : RemoteSetup
    }

    /**
     * The peer's `a=tls-id` (RFC 8842 §5.3) as last signaled — the baseline a new-association request is
     * detected against. Not-declared is a *different fact* from any particular value (it means the peer
     * says nothing about association identity and we infer from the fingerprint), so it is a case, not a
     * null that every read site would have to remember to mean that.
     */
    private sealed interface RemoteTlsId {
        data object NotDeclared : RemoteTlsId

        data class Declared(
            val tlsId: TlsId,
        ) : RemoteTlsId
    }

    /**
     * A trickled `candidate:` line and the ICE generation the *caller* named for it (RFC 8838 §3.1) —
     * kept together because a candidate parked before ICE starts must be replayed with the generation it
     * arrived with, not with whichever one has become current by the time the queue is flushed. That is
     * the same class of mistake as reading the tag from the wrong end of a restart.
     */
    private data class TrickledCandidate(
        val line: String,
        val generation: CandidateGeneration,
    )

    /** The peer's ICE credentials as last signaled — the baseline a peer-initiated restart is detected against. */
    private sealed interface RemoteIceCredentials {
        data object NotReceived : RemoteIceCredentials

        data class Received(
            val credentials: IceCredentials,
        ) : RemoteIceCredentials
    }

    /** What the next [createOffer] must carry. */
    private sealed interface NegotiationIntent {
        /** An ordinary offer on the current ICE generation. */
        data object Fresh : NegotiationIntent

        /** An offer carrying a new ICE generation (RFC 8445 §9) — see [RtcPeerConnection.restartIce]. */
        data object IceRestart : NegotiationIntent
    }

    /** A data channel asked for before the peer was verified: it becomes the real one when [bind] succeeds. */
    private class PendingChannel(
        private val config: DataChannelConfig,
    ) : Connection<DataChannelPayload> {
        private val real = CompletableDeferred<Connection<DataChannelPayload>>()

        override val id: Long get() = if (real.isCompleted && !real.isCancelled) real.getCompleted().id else -1L

        override suspend fun send(message: DataChannelPayload) = real.await().send(message)

        override fun receive(): Flow<DataChannelPayload> = flow { emitAll(real.await().receive()) }

        override suspend fun close() {
            // Closed before it was opened: whoever waits on it is told, and [bind] closes what it opens.
            if (!real.completeExceptionally(SctpClosedException(null)) && !real.isCancelled) real.getCompleted().close()
        }

        suspend fun bind(machine: DataChannelMachine) {
            try {
                val connection = machine.open(config)
                if (!real.complete(connection)) connection.close()
            } catch (e: CancellationException) {
                fail(SctpClosedException(null))
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                fail(e)
            }
        }

        fun fail(cause: Throwable) {
            real.completeExceptionally(cause)
        }
    }

    private companion object {
        /** 16 lowercase hex digits, well inside RFC 8839 section 5.1's 1 to 32 characters. */
        const val FOUNDATION_RADIX = 16
        const val FOUNDATION_DIGITS = 16

        /** The offer/answer rules ignore the time they are called with. */
        val JSEP_TIME: Instant = Instant.fromEpochSeconds(0)

        /** Diagnostics come in bursts: a restart drops a handful of candidates, a lost interface refuses a few datagrams. */
        const val DIAGNOSTIC_BUFFER = 64
    }
}

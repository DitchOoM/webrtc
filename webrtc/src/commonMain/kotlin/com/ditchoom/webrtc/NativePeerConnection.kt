@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc

import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.SystemEntropy
import com.ditchoom.webrtc.dtls.DtlsCertificate
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.CandidateParse
import com.ditchoom.webrtc.ice.CandidatePrivacy
import com.ditchoom.webrtc.ice.CheckLimit
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.DefaultNetworks
import com.ditchoom.webrtc.ice.Driven
import com.ditchoom.webrtc.ice.Foundation
import com.ditchoom.webrtc.ice.GatheredCandidate
import com.ditchoom.webrtc.ice.GatheringRound
import com.ditchoom.webrtc.ice.HostCandidateLookup
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceCandidateLine
import com.ditchoom.webrtc.ice.IceCredentials
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceGeneration
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.Jitter
import com.ditchoom.webrtc.ice.LaterServers
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.MdnsAdvertisement
import com.ditchoom.webrtc.ice.MdnsAdvertiser
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.ice.MdnsHostName
import com.ditchoom.webrtc.ice.MdnsNameCheck
import com.ditchoom.webrtc.ice.NetworkImprovements
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.ice.driveDatagrams
import com.ditchoom.webrtc.ice.resolveHostCandidate
import com.ditchoom.webrtc.sctp.datachannel.AssociationEnd
import com.ditchoom.webrtc.sctp.datachannel.ChannelListener
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sdp.AppliedSdpType
import com.ditchoom.webrtc.sdp.DataChannelParameters
import com.ditchoom.webrtc.sdp.Fingerprint
import com.ditchoom.webrtc.sdp.JsepCheck
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.JsepEvent
import com.ditchoom.webrtc.sdp.JsepOutput
import com.ditchoom.webrtc.sdp.JsepSession
import com.ditchoom.webrtc.sdp.SdpParseResult
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SessionDescription
import com.ditchoom.webrtc.sdp.SetupRole
import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.sdp.TlsId
import com.ditchoom.webrtc.sdp.fingerprints
import com.ditchoom.webrtc.sdp.icePwd
import com.ditchoom.webrtc.sdp.iceUfrag
import com.ditchoom.webrtc.sdp.setup
import com.ditchoom.webrtc.sdp.tlsId
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The [PeerConnection] this library implements itself, on every target that has UDP.
 *
 * It is the negotiation: descriptions, credentials and candidates, under one mutex. Everything on the wire belongs to one
 * [SessionMachine] on one loop, which this class reaches by posting commands and hears from through [SessionEvents]. The loop is the
 * session's only coroutine of any length; the others wait for something outside it (a gathering plan, a name lookup, the
 * application's network monitor).
 *
 * [createOffer] and [createAnswer] write text and change nothing. Applying one of our descriptions begins what it announces, and a
 * rollback undoes exactly that: see [Agreed], [Proposal] and [Announced], which between them hold all there is to a negotiation.
 *
 * The offerer is ICE-controlling (RFC 8445 section 6.1.1). The DTLS role, and with it the SCTP role, follows `a=setup` (RFC 8842).
 *
 * Cancelling [scope] ends the session as [close] does: the peer is told, within [PeerConnectionConfig.gracefulShutdownTimeout]. It belongs to
 * [scope] until one of the two happens, also when the peer has ended it: its sockets, keys and timers go then, and messages that had arrived stay
 * for the application to read. So a scope that waits for its children waits for that.
 *
 * @param network where ends are opened and what the session waits on; also its clock.
 * @param gathering which ends, asked once per ICE generation.
 * @param dtls how it speaks DTLS. Every connection makes a certificate of its own.
 * @param limit of the connectivity checks, for all sessions that share it.
 * @param jitter of the time between checks.
 * @param watched what [IceRestartPolicy.Automatic] watches, asked when the first description is applied and not on the application's thread.
 */
@InternalWebRtcApi
@OptIn(ExternalPeerConnectionImplementation::class)
public class NativePeerConnection(
    private val scope: CoroutineScope,
    private val network: IceNetwork,
    private val gathering: IceGatheringPolicy,
    private val dtls: PureKotlinDtls = PureKotlinDtls(),
    private val config: PeerConnectionConfig = PeerConnectionConfig.Default,
    private val limit: CheckLimit = CheckLimit(),
    private val jitter: Jitter = Jitter.fresh(),
    private val watched: () -> WatchedNetwork = { WatchedNetwork.None },
) : PeerConnection {
    /** What became of the data channels. */
    private sealed interface ChannelsUp {
        class Open(
            val wire: ChannelsOnWire,
        ) : ChannelsUp

        /** The session ended before its peer was verified. */
        data object Never : ChannelsUp
    }

    /**
     * Who we are to the peer: the certificate, and the `a=tls-id` (RFC 8842 section 5.3) of the one association a connection has. They are
     * the same in every description, also after a rollback.
     */
    private class Identity(
        val fingerprint: Fingerprint,
        val tlsId: TlsId,
    )

    /** Where the certificate's key is. It has one owner at a time, who closes it. */
    private sealed interface Certificate {
        /** Made when the first description is written, because its fingerprint is in it. */
        data object NotMade : Certificate

        /** Being made since [makeCertificate]. */
        class Coming(
            val key: CompletableDeferred<Result<DtlsCertificate>>,
        ) : Certificate

        class AtHand(
            val identity: Identity,
            val key: DtlsCertificate,
        ) : Certificate

        class WithTheSession(
            val identity: Identity,
        ) : Certificate
    }

    /** A session on the wire: one machine on one loop, and the coroutines that wait for something outside it. */
    private class Wire(
        val machine: SessionMachine,
        val loop: DatagramLoop,
        val listener: Listener,
    )

    /** What the last completed exchange settled. A rollback leads back here. */
    private sealed interface Agreed {
        data object Nothing : Agreed

        class Session(
            val wire: Wire,
            /** Our current ICE generation. */
            val generation: IceGeneration,
            val role: DtlsRole,
            val peer: PeerTerms,
        ) : Agreed
    }

    /** What applying one of our descriptions began, and so what [undo] has to take back. */
    private sealed interface Announced {
        /** What was announced as ours. */
        val generation: IceGeneration

        /** What was agreed already: it began nothing. */
        class Same(
            val session: Agreed.Session,
        ) : Announced {
            override val generation: IceGeneration = session.generation
        }

        /** The session itself. */
        class FirstSession(
            val wire: Wire,
            override val generation: IceGeneration,
        ) : Announced

        /** One ICE generation beside the current one, for which [plan] is being made. */
        class Restart(
            val session: Agreed.Session,
            override val generation: IceGeneration,
            val plan: Job,
        ) : Announced
    }

    /** The exchange in progress. */
    private sealed interface Proposal {
        data object None : Proposal

        class OurOffer(
            val announced: Announced,
        ) : Proposal

        /** It has begun nothing: its [peer] and the candidates [heard] for it wait for our answer. */
        class TheirOffer(
            val peer: PeerTerms,
            val heard: HeldCandidates,
        ) : Proposal

        /** A provisional answer has settled the exchange, and [by] whoever gave it the final one is still to come. */
        class Provisional(
            val by: Side,
        ) : Proposal
    }

    /** What a connection needs for its first description. It takes random numbers, and is made where descriptions are written. */
    private class Drafts {
        val jsep = JsepSession()

        /** What the next description that begins something will announce: until it is applied, a draft in as many texts as were written. */
        var nextGeneration: IceGeneration = IceGeneration.fresh()
    }

    private val made = lazy(::Drafts)
    private val drafts by made
    private val jsep get() = drafts.jsep

    /** Whether anything of it has been made that took more than memory. */
    internal val hasBegun: Boolean get() = made.isInitialized()
    private val negotiationLock = Mutex()

    private val _connectionState = MutableStateFlow<PeerConnectionState>(PeerConnectionState.New)
    override val connectionState: StateFlow<PeerConnectionState> get() = _connectionState

    private val _negotiation = MutableStateFlow<Negotiation>(Negotiation.Stable(Negotiation.Settled.Nothing))
    override val negotiation: StateFlow<Negotiation> get() = _negotiation

    private fun applied(
        by: Side,
        description: Description,
    ) = _negotiation.update { it.after(by, description) }

    private val _peerMessageLimit = MutableStateFlow<PeerMessageLimit>(PeerMessageLimit.NotYetNegotiated)

    override val peerMessageLimit: StateFlow<PeerMessageLimit> get() = _peerMessageLimit

    /** What we trickle and nobody has read yet. Elements are put in and taken back under [negotiationLock]. */
    private val outgoing = TrickledCandidates()
    override val localIceCandidates: ReceiveChannel<IceTrickle> get() = outgoing.channel

    private val channelsUp = CompletableDeferred<ChannelsUp>()

    private val arrived = Channel<DataChannel>(Channel.UNLIMITED)
    override val incomingDataChannels: ReceiveChannel<DataChannel> get() = arrived

    private val _negotiationNeeded = MutableStateFlow<NegotiationNeed>(NegotiationNeed.NotNeeded)
    override val negotiationNeeded: StateFlow<NegotiationNeed> get() = _negotiationNeeded

    /** Whether a data channel was asked for; [negotiationNeeded] says so for as long as there is no session. */
    private enum class Wanted { Nothing, DataChannel }

    /** Under [negotiationLock]. */
    private var wanted = Wanted.Nothing

    private val journal = DiagnosticJournal()
    override val diagnostics: SharedFlow<SessionDiagnostic> get() = journal

    private fun report(diagnostic: SessionDiagnostic) = journal.write(diagnostic)

    private val waitingChannels = WaitingChannels()

    // Negotiation state: touched only under [negotiationLock].
    private var agreed: Agreed = Agreed.Nothing
    private var proposal: Proposal = Proposal.None
    private var certificate: Certificate = Certificate.NotMade

    private var nextGeneration: IceGeneration
        get() = drafts.nextGeneration
        set(next) {
            drafts.nextGeneration = next
        }

    /** The generations [restartIce] wants replaced; an offer that announces one of them restarts instead. */
    private var unwanted: Set<Ufrag> = emptySet()

    /** Candidates of the peer's that came before any description of its was settled. */
    private val early = heldCandidates()

    private fun heldCandidates() =
        HeldCandidates {
            val dropped = it.candidate
            val reason = CandidateDiscardReason.UnappliedGenerationOverflow(dropped.generation)
            report(SessionDiagnostic.RemoteCandidateDiscarded(dropped.line, reason))
        }

    // ------------------------------------------------------------------------------------------------ the wire

    /** What the loop has for the coroutine that signals. */
    private sealed interface Gathered {
        class Candidate(
            val candidate: GatheredCandidate,
        ) : Gathered

        class End(
            val ufrag: Ufrag,
        ) : Gathered
    }

    /** Hears one [SessionMachine], on its loop. */
    private inner class Listener(
        /** Parent of the coroutines beside the loop. What fails in one of them does not touch the others or the application's scope. */
        val helpers: CompletableJob,
    ) : SessionEvents {
        private var voice = Voice.Heard

        val ended = CompletableDeferred<Remaining>()
        val gathered = Channel<Gathered>(Channel.UNLIMITED)
        val restartHelps = Channel<RestartReason>(REASONS, BufferOverflow.DROP_OLDEST)
        val silent = Channel<Unit>(Channel.CONFLATED)

        /** On the loop: the description that began this session is rolled back, and nothing it still does is news. */
        fun silence() {
            voice = Voice.Silenced
        }

        override fun onState(state: PeerConnectionState) {
            if (voice == Voice.Heard) become(state)
        }

        override fun onGathered(candidate: GatheredCandidate) {
            gathered.trySend(Gathered.Candidate(candidate))
        }

        override fun onGathered(ufrag: Ufrag) {
            gathered.trySend(Gathered.End(ufrag))
        }

        override fun onDiagnostic(diagnostic: SessionDiagnostic) {
            if (voice == Voice.Heard) report(diagnostic)
        }

        override fun onRestartHelps(why: RestartReason) {
            restartHelps.trySend(why)
        }

        override fun onSilent() {
            silent.trySend(Unit)
        }

        override fun onChannels(channels: ChannelsOnWire) {
            endOf = channels.endOf
            channelsUp.complete(ChannelsUp.Open(channels))
        }

        private var endOf: (AssociationEnd) -> ConnectionEnd = { ConnectionEnd.Closed(Side.Peer) }

        override fun onChannel(config: DataChannelConfig): ChannelListener =
            ArrivingChannel(SessionChannel(config, connectionState, leaving, memory, endOf), arrived)

        override fun onNoMoreChannels() = Unit // the end of the session follows, and closes the queue

        override fun onConcluded(end: ConnectionEnd) {
            if (voice == Voice.Heard) over(end)
        }

        override fun onRefused() {
            refused.complete(Unit)
        }

        override fun onOver(
            end: ConnectionEnd,
            remaining: Remaining,
        ) {
            helpers.cancel()
            if (voice == Voice.Heard) over(end)
            ended.complete(remaining)
        }
    }

    private enum class Voice { Heard, Silenced }

    /** Whether a description has asked for another association than there is. It happens once: the session does not outlive it. */
    private enum class Refusal { None, Begun }

    /** Under [negotiationLock]. */
    private var refusal = Refusal.None

    /** Completed when the association of a session that was refused is closed, or the session is over. */
    private val refused = CompletableDeferred<Unit>()

    private val finished = CompletableDeferred<ConnectionEnd>()

    private val leaving = Leaving(scope.coroutineContext[Job], journal::write)
    private val memory get() = config.sctpConfig.bufferFactory

    /** The gathering policy left something out. */
    internal fun noticed(notice: IceGatheringNotice) = report(SessionDiagnostic.CandidateUnavailable(notice))

    /** Returns when the connection is over, however it came to that. */
    internal suspend fun awaitEnd() {
        finished.await()
    }

    /** What every call says when there is no session any more. */
    private fun closed() = WebRtcException((if (finished.isCompleted) finished.getCompleted() else ConnectionEnd.Closed(Side.Here)).kind())

    /** Any state but the last one, which [over] sets and nothing changes. */
    private fun become(state: PeerConnectionState) = _connectionState.update { if (finished.isCompleted) it else state }

    /**
     * Nothing more happens in this connection, whoever ended it: whoever waits for something from it is told, and every call says so from now
     * on. The first end stands.
     */
    private fun over(end: ConnectionEnd) {
        if (!finished.complete(end)) return
        refused.complete(Unit)
        channelsUp.complete(ChannelsUp.Never)
        waitingChannels.end(end)
        arrived.close()
        outgoing.close()
        _negotiationNeeded.value = NegotiationNeed.NotNeeded
        _negotiation.value = Negotiation.Closed
        _connectionState.value = end.state()
    }

    /** Runs [action] on the loop and waits for its answer. @throws WebRtcException when the loop has ended. */
    private suspend fun <T> Wire.onLoop(action: SessionMachine.(DatagramHost, Nanos) -> T): T {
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
                    done.completeExceptionally(closed())
                }
            },
        )
        return done.await()
    }

    /** Runs [action] on the loop after what was posted before it; nothing when the loop has ended. */
    private fun Wire.post(action: SessionMachine.(Nanos) -> Unit) = loop.post(LoopCommand { _, now -> machine.action(now) })

    /**
     * Runs [block] beside the loop, until it is done or the session is over. What the application's code throws in it goes to [failed]. Its
     * own time limits are among that: only a cancellation of the session's is one. Off the scope's thread, which may be waiting for its end.
     */
    private fun Wire.helper(
        failed: (Throwable) -> Unit,
        block: suspend () -> Unit,
    ): Job =
        CoroutineScope(scope.coroutineContext + network.setup + listener.helpers).launch {
            guarded(failed) { block() }
        }

    private suspend inline fun guarded(
        failed: (Throwable) -> Unit,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (
            @Suppress("TooGenericExceptionCaught") threw: Throwable,
        ) {
            currentCoroutineContext().ensureActive()
            failed(threw)
        }
    }

    /** Puts the session on the wire, with [nextGeneration] as its first. */
    private suspend fun begin(role: IceRole): Announced.FirstSession {
        val own = certificate as? Certificate.AtHand ?: throw wrongState(JsepError.NotOurDescription)
        val policy = restartPolicyNow()
        val generation = nextGeneration
        val port = network.enter()
        val listener = Listener(SupervisorJob(scope.coroutineContext[Job]))
        lateinit var machine: SessionMachine
        become(PeerConnectionState.Connecting)
        val loop =
            try {
                driveDatagrams(scope, port, config.iceConfig.bufferFactory) { loop ->
                    machine = SessionMachine(port, loop, role, generation, config, own.key, dtls.config, limit, listener, jitter)
                    Driven(machine, machine)
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") threw: Throwable,
            ) {
                listener.helpers.cancel()
                become(PeerConnectionState.New)
                throw threw
            }
        certificate = Certificate.WithTheSession(own.identity)
        nextGeneration = IceGeneration.fresh()
        val wire = Wire(machine, loop, listener)
        outgoing.announce(generation.credentials.ufrag)
        wire.helper(::report) {
            val published = PublishedFoundations()
            for (gathered in listener.gathered) {
                when (gathered) {
                    is Gathered.Candidate ->
                        signal(wire, gathered.candidate, published) { advertiser, name ->
                            checkInTheBackground(wire, advertiser, name, gathered.candidate.candidate.address)
                        }
                    is Gathered.End ->
                        tell(gathered.ufrag, IceTrickle.EndOfCandidates(localGenerationOf(gathered.ufrag)))
                }
            }
        }
        wire.helper(::report) { bindWaitingChannels() }
        when (policy) {
            IceRestartPolicy.Manual, IceRestartPolicy.Automatic -> Unit
            IceRestartPolicy.OnLostPath -> {
                val restarts = restartPolicy(wire, generation)
                wire.helper(::report) { restarts.run() }
            }
            is IceRestartPolicy.OnNetworkChange -> {
                val restarts = restartPolicy(wire, generation)
                wire.helper(::report) { restarts.run() }
                wire.helper(::report) { for (why in listener.restartHelps) restarts.restartWouldHelp(why) }
                wire.helper(::report) {
                    for (silent in listener.silent) {
                        val interfaces = policy.monitor.interfaces()
                        wire.onLoop { host, now -> hostHas(interfaces, host, now) }
                    }
                }
                wire.onLoop { _, _ -> gathering.watchBegins() }
                wire.helper({ stopped ->
                    report(SessionDiagnostic.NetworkWatcherStopped(stopped))
                    wire.post { gathering.watchEnds() }
                }) { watchNetwork(wire, policy.monitor) }
            }
        }
        gather(wire, wire.onLoop { _, _ -> gathering.round })
        return Announced.FirstSession(wire, generation)
    }

    /** [PeerConnectionConfig.iceRestartPolicy], and for [IceRestartPolicy.Automatic] what that is here. */
    private suspend fun restartPolicyNow(): IceRestartPolicy {
        val set = config.iceRestartPolicy
        if (set != IceRestartPolicy.Automatic) return set
        var here: IceRestartPolicy = IceRestartPolicy.Manual
        guarded({ report(SessionDiagnostic.NetworkWatcherStopped(it)) }) {
            when (val found = withContext(network.setup) { watched() }) {
                WatchedNetwork.None -> Unit
                is WatchedNetwork.By -> here = IceRestartPolicy.OnNetworkChange(found.monitor)
            }
        }
        return here
    }

    private fun report(threw: Throwable) = report(SessionDiagnostic.InternalFailure(threw))

    /** Asks for a plan and has it carried out for the generation of [round]. */
    private fun gather(
        wire: Wire,
        round: GatheringRound,
    ): Job =
        wire.helper(
            // The application's code: its failure is this generation's candidates, not the application's scope.
            failed = {
                report(SessionDiagnostic.GatheringFailed(it))
                wire.post { gathering.gatherNoMore(round) }
            },
        ) {
            val plan = gathering.plan()
            wire.loop.post(LoopCommand { host, _ -> wire.machine.gather(plan, round, host) })
            when (val later = plan.later) {
                LaterServers.None -> Unit
                is LaterServers.LookedUp -> {
                    later.find { server ->
                        wire.loop.post(LoopCommand { host, _ -> wire.machine.gathering.gatherFrom(server, plan.offer, round, host) })
                    }
                    wire.post { gathering.gatherNoMore(round) }
                }
            }
        }

    /** Takes back what applying the description of [announced] began, and nothing else. Without a session the state is the caller's. */
    private suspend fun undo(announced: Announced) {
        when (announced) {
            is Announced.Same -> Unit
            is Announced.FirstSession -> {
                val wire = announced.wire
                val key =
                    wire.onLoop { _, _ ->
                        wire.listener.silence()
                        giveBackCertificate()
                    }
                certificate = Certificate.AtHand(identity(), key)
                wire.end()
            }
            is Announced.Restart -> {
                announced.plan.cancel()
                announced.session.wire.onLoop { host, now -> withdrawRestart(host, now) }
            }
        }
        if (announced !is Announced.Same) outgoing.withdraw(announced.generation.credentials.ufrag)
    }

    /** Ends the session and returns when its peer has been told and its host ends are closed. */
    private suspend fun Wire.end() {
        loop.stop()
        // Relays a server is slow to take back are not the application's to wait for.
        when (listener.ended.await()) {
            Remaining.Nothing -> loop.join()
            Remaining.RelaysReturning -> Unit
        }
    }

    private suspend fun bindWaitingChannels() {
        when (val up = channelsUp.await()) {
            ChannelsUp.Never -> Unit
            is ChannelsUp.Open -> waitingChannels.bindTo(up.wire)
        }
    }

    // ------------------------------------------------------------------------------------------------ what a description says

    /** What the session is by the descriptions applied so far. */
    private val announced: Announced?
        get() =
            when (val p = proposal) {
                is Proposal.OurOffer -> p.announced
                Proposal.None, is Proposal.TheirOffer, is Proposal.Provisional ->
                    when (val a = agreed) {
                        Agreed.Nothing -> null
                        is Agreed.Session -> Announced.Same(a)
                    }
            }

    /**
     * Makes the certificate now, off the caller's thread and beside whatever the application does until it wants the first description. Call at
     * most once, before anything else.
     */
    internal fun makeCertificate() {
        val coming = Certificate.Coming(CompletableDeferred())
        certificate = coming
        // It runs also when the scope ends first: then [close] waits for the key and frees it.
        scope.launch(network.setup, CoroutineStart.ATOMIC) { coming.key.complete(runCatching { dtls.newCertificate() }) }
    }

    private suspend fun identity(): Identity =
        when (val c = certificate) {
            Certificate.NotMade -> have(dtls.newCertificate())
            is Certificate.Coming -> {
                val key = c.key.await()
                if (key.isFailure) certificate = Certificate.NotMade // the next description tries again
                have(key.getOrThrow())
            }
            is Certificate.AtHand -> c.identity
            is Certificate.WithTheSession -> c.identity
        }

    private fun have(key: DtlsCertificate): Identity {
        val identity = Identity(Fingerprint("sha-256", key.fingerprint.sdpValue), TlsId.fresh())
        certificate = Certificate.AtHand(identity, key)
        return identity
    }

    /** What an offer written now announces, whether it has begun or not. */
    private fun offered(): IceGeneration {
        val current = announced?.generation
        return if (current != null && current.credentials.ufrag !in unwanted) current else nextGeneration
    }

    /** What the answer to [offer] announces: a new generation exactly when the peer restarted (RFC 9429 section 5.3.1). */
    private fun answered(offer: PeerTerms): IceGeneration =
        when (val a = agreed) {
            Agreed.Nothing -> nextGeneration
            is Agreed.Session -> if (offer.restartSince(a.peer)) nextGeneration else a.generation
        }

    /** Begins what one of our descriptions announces with [credentials], if it is anything new. */
    private suspend fun announce(
        credentials: IceCredentials,
        role: IceRole,
    ): Announced =
        when (val a = agreed) {
            Agreed.Nothing -> begin(role)
            is Agreed.Session ->
                when (credentials) {
                    a.generation.credentials -> Announced.Same(a)
                    nextGeneration.credentials -> {
                        val generation = nextGeneration
                        nextGeneration = IceGeneration.fresh()
                        outgoing.announce(generation.credentials.ufrag)
                        val round = a.wire.onLoop { host, now -> restart(generation, host, now) }
                        Announced.Restart(a, generation, gather(a.wire, round))
                    }
                    else -> throw wrongState(JsepError.NotOurDescription)
                }
        }

    // ------------------------------------------------------------------------------------------------ PeerConnection

    /**
     * One step of the negotiation. A caller that is cancelled before it begins has done nothing; one that is cancelled later gets the answer all
     * the same, because the step is done and the application has to know what came of it.
     *
     * @throws WebRtcException when the connection is over, by whoever.
     */
    private suspend fun <T> negotiate(step: suspend () -> T): T =
        negotiationLock.withLock {
            toItsEnd {
                if (finished.isCompleted) jsep.handle(JsepEvent.Close, JSEP_TIME)
                if (jsep.signalingState == SignalingState.Closed) throw closed()
                if (refusal == Refusal.Begun && !refused.isCompleted) throw wrongState(JsepError.AssociationEnding)
                step()
            }
        }

    /**
     * Runs [step] off the caller's thread, and answers what it answers also to a caller that was cancelled meanwhile. In this order: a
     * change of the dispatcher tells a cancelled caller so on the way back, unless it is inside of what cannot be cancelled.
     */
    private suspend fun <T> toItsEnd(step: suspend () -> T): T = withContext(NonCancellable) { withContext(network.setup) { step() } }

    /**
     * A step that applies a description. When it asks for another association, this returns when the one there was is closed, which takes no
     * longer than [PeerConnectionConfig.gracefulShutdownTimeout]. Meanwhile the connection can be closed, and other descriptions are refused.
     */
    private suspend fun describe(step: suspend () -> Unit) {
        val outcome =
            negotiate {
                try {
                    step()
                } finally {
                    seeWhatIsNeeded()
                }
                refusal
            }
        when (outcome) {
            Refusal.None -> Unit
            Refusal.Begun -> toItsEnd { refused.await() }
        }
    }

    private fun refusedIn(type: SdpType): Nothing = throw wrongState(JsepError.InvalidTransition(jsep.signalingState, Side.Here, type))

    /** The last texts written, which are the ones that can be applied (W3C `[[LastCreatedOffer]]` and `[[LastCreatedAnswer]]`). */
    private sealed interface Written {
        data object Nothing : Written

        class Text(
            val sdp: String,
        ) : Written
    }

    private var lastOffer: Written = Written.Nothing
    private var lastAnswer: Written = Written.Nothing

    override suspend fun createOffer(): Outcome<Description.Offer, NotWritten> =
        try {
            Outcome.ok(negotiate { writeOffer() })
        } catch (e: WebRtcException) {
            Outcome.failed(e.notWritten())
        }

    override suspend fun createAnswer(): Outcome<Description.Answer, NotWritten> =
        try {
            Outcome.ok(negotiate { writeAnswer() })
        } catch (e: WebRtcException) {
            Outcome.failed(e.notWritten())
        }

    private suspend fun writeOffer(): Description.Offer {
        checkState(Side.Here, SdpType.Offer)
        val sdp = jsep.createOffer(localParams(offered(), offeredSetup())).toText()
        lastOffer = Written.Text(sdp)
        return Description.Offer(sdp)
    }

    private suspend fun writeAnswer(): Description.Answer {
        checkState(Side.Here, SdpType.Answer)
        val params =
            when (val p = proposal) {
                is Proposal.TheirOffer -> localParams(answered(p.peer), setupFor(p.peer))
                is Proposal.Provisional -> {
                    val session = agreed as? Agreed.Session ?: refusedIn(SdpType.Answer)
                    localParams(session.generation, session.role.asSetup())
                }
                Proposal.None, is Proposal.OurOffer -> refusedIn(SdpType.Answer)
            }
        val sdp = jsep.createAnswer(params).toText()
        lastAnswer = Written.Text(sdp)
        return Description.Answer(sdp)
    }

    /** @throws WebRtcException when a description of this [type] cannot be applied now, whatever is in it. */
    private fun checkState(
        endpoint: Side,
        type: SdpType,
    ) {
        when (val verdict = jsep.check(endpoint, type)) {
            JsepCheck.Legal -> Unit
            is JsepCheck.Refused -> {
                val error = verdict.error
                throw if (endpoint == Side.Peer &&
                    error is JsepError.InvalidTransition
                ) {
                    unusable(error.asRejectReason())
                } else {
                    wrongState(error)
                }
            }
        }
    }

    /**
     * The `a=setup` of an offer: `actpass`, also in a later one, as the DTLS association goes on for as long as the tls-id and the fingerprint
     * say so (RFC 8842 section 5.5). A peer that never gave a tls-id has only the role to tell that by. Firefox answers `active` to every
     * `actpass` that comes with an ICE restart, also when it is the server of an association that it keeps, and so does Pion. Such a peer is
     * offered the role this side has, which leaves it the one it has; libwebrtc takes that as well (`JsepTransport::NegotiateDtlsRole`).
     */
    private fun offeredSetup(): SetupRole {
        val session = agreed
        return if (session is Agreed.Session && session.peer.tlsId == PeerTerms.Declared.Not) session.role.asSetup() else SetupRole.ActPass
    }

    /**
     * The `a=setup` that complements the offer's (RFC 8842 section 5.3): passive to an active peer, active to any other. An association
     * that exists keeps its roles, and an offer of `actpass` leaves them to us, so then the answer repeats ours; it is what an offerer
     * that wants to keep the association sends (section 5.5), and what makes a restart of the peer's answerable. A peer that insists on
     * the other role gets the complement, and its description is refused when it settles.
     */
    private fun setupFor(offer: PeerTerms): SetupRole {
        val declared = offer.setup
        val session = agreed
        return when {
            declared is PeerTerms.Declared.As && declared.value == SetupRole.Active -> SetupRole.Passive
            declared is PeerTerms.Declared.As && declared.value == SetupRole.Passive -> SetupRole.Active
            session is Agreed.Session -> session.role.asSetup()
            else -> SetupRole.Active
        }
    }

    private fun DtlsRole.asSetup(): SetupRole = if (this == DtlsRole.Client) SetupRole.Active else SetupRole.Passive

    /** For the interop lanes, which check that a peer negotiated what the lane is about. */
    public suspend fun handshake(): HandshakeResult =
        (agreed as? Agreed.Session)?.wire?.onLoop { _, _ -> handshake } ?: HandshakeResult.NotThere

    override suspend fun restartIce(): Unit = negotiationLock.withLock { toItsEnd { requestIceRestart() } }

    override suspend fun setLocalDescription(): Outcome<Description, NotApplied> =
        try {
            Outcome.ok(writeAndApply())
        } catch (e: WebRtcException) {
            Outcome.failed(e.notApplied())
        }

    private suspend fun writeAndApply(): Description {
        lateinit var written: Description
        describe {
            written =
                when (jsep.signalingState) {
                    // In the last of these it is refused, as in a browser: only the peer's word is missing there.
                    SignalingState.Stable, SignalingState.HaveLocalOffer, SignalingState.HaveRemotePrAnswer -> writeOffer()
                    SignalingState.HaveRemoteOffer, SignalingState.HaveLocalPrAnswer, SignalingState.Closed -> writeAnswer()
                }
            applyOurs(written)
        }
        return written
    }

    override suspend fun setLocalDescription(description: Description): Outcome<Unit, NotApplied> =
        try {
            describe { applyOurs(description) }
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.notApplied())
        }

    override suspend fun setLocalDescriptionWithCandidates(patience: Duration): Outcome<GatheredDescription, NotApplied> =
        setLocalDescription().fold({ withCandidates(it, patience, outgoing.gathered) }, { Outcome.failed(it) })

    override suspend fun rollback(): Outcome<Unit, NotApplied> =
        try {
            describe { rollBack() }
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.notApplied())
        }

    private suspend fun applyOurs(description: Description) {
        checkState(Side.Here, description.type.sdpType)
        val last = if (description is Description.Offer) lastOffer else lastAnswer
        if (last !is Written.Text || last.sdp != description.sdp) throw wrongState(JsepError.NotOurDescription)
        val parsed = parseOrThrow(description.sdp)
        val event = JsepEvent.SetLocalDescription.Apply(description.type, parsed)
        val credentials = parsed.iceCredentials(Spokesman.EachSection)
        when (description) {
            is Description.Offer -> applyOurOffer(credentials, event)
            is Description.Answer, is Description.ProvisionalAnswer ->
                applyOurAnswer(credentials, parsed.transportSetup(Spokesman.EachSection), event)
        }
        applied(Side.Here, description)
    }

    private suspend fun applyOurOffer(
        credentials: IceCredentials?,
        event: JsepEvent.SetLocalDescription.Apply,
    ) {
        val pending =
            when (val p = proposal) {
                Proposal.None -> null
                is Proposal.OurOffer -> p.announced
                is Proposal.TheirOffer, is Proposal.Provisional -> return applyJsep(event)
            }
        if (credentials == null) throw wrongState(JsepError.NotOurDescription)
        if (pending != null && pending.generation.credentials == credentials) return applyJsep(event)
        if (!mayAnnounce(credentials)) throw wrongState(JsepError.NotOurDescription)
        // The one it replaces ends first: they share the certificate, and an ICE agent proposes one generation at a time.
        if (pending != null) undo(pending)
        val announced =
            try {
                announce(credentials, IceRole.Controlling)
            } catch (
                @Suppress("TooGenericExceptionCaught") threw: Throwable,
            ) {
                if (pending != null) withdrawn()
                throw threw
            }
        proposal = Proposal.OurOffer(announced)
        applyJsep(event)
    }

    /** Whether [credentials] are those of a generation that has begun or can begin now. */
    private fun mayAnnounce(credentials: IceCredentials): Boolean =
        credentials == nextGeneration.credentials || credentials == (agreed as? Agreed.Session)?.generation?.credentials

    private suspend fun applyOurAnswer(
        credentials: IceCredentials?,
        setup: SetupRole?,
        event: JsepEvent.SetLocalDescription.Apply,
    ) {
        val role =
            when (setup) {
                SetupRole.Active -> DtlsRole.Client
                SetupRole.Passive -> DtlsRole.Server
                SetupRole.ActPass, SetupRole.HoldConn, null -> null
            }
        when (val p = proposal) {
            is Proposal.TheirOffer -> {
                // The answer to an offer that was rolled back, or that another one replaced, can be told by these two.
                val expected = answered(p.peer).credentials
                if (role == null || credentials != expected || !complements(role, p.peer)) {
                    throw wrongState(JsepError.NotOurDescription)
                }
                settle(announce(expected, IceRole.Controlled), p.peer, p.heard, role)
            }
            is Proposal.Provisional -> {
                val session = agreed as? Agreed.Session
                if (p.by == Side.Peer || session == null) return applyJsep(event)
                if (role != session.role || credentials != session.generation.credentials) {
                    throw wrongState(JsepError.NotOurDescription)
                }
            }
            Proposal.None, is Proposal.OurOffer -> return applyJsep(event)
        }
        answeredWith(event.type, Side.Here)
        applyJsep(event)
    }

    private fun complements(
        ours: DtlsRole,
        offer: PeerTerms,
    ): Boolean =
        when (val declared = offer.setup) {
            PeerTerms.Declared.Not -> true
            is PeerTerms.Declared.As ->
                when (declared.value) {
                    SetupRole.Active -> ours == DtlsRole.Server
                    SetupRole.Passive -> ours == DtlsRole.Client
                    SetupRole.ActPass, SetupRole.HoldConn -> true
                }
        }

    private fun answeredWith(
        type: AppliedSdpType,
        by: Side,
    ) {
        proposal = if (type == AppliedSdpType.PrAnswer) Proposal.Provisional(by) else Proposal.None
    }

    override suspend fun setRemoteDescription(description: Description): Outcome<Unit, RemoteNotApplied> =
        try {
            describe {
                checkState(Side.Peer, description.type.sdpType)
                val parsed = parseOrThrow(description.sdp)
                val peer = PeerTerms.of(parsed, spokesman(description))
                val event = JsepEvent.SetRemoteDescription.Apply(description.type, parsed)
                when (description) {
                    is Description.Offer -> applyTheirOffer(peer, event)
                    is Description.Answer, is Description.ProvisionalAnswer -> applyTheirAnswer(peer, event)
                }
                applied(Side.Peer, description)
            }
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.remoteNotApplied())
        }

    /** Before the first answer every section of a bundle still speaks for itself. */
    private fun spokesman(description: Description): Spokesman =
        if (description is Description.Offer && agreed == Agreed.Nothing) Spokesman.EachSection else Spokesman.TaggedSection

    /** Keeps the peer's offer until our answer is applied. An offer of ours that has no answer yet gives way to it, as in a browser. */
    private suspend fun applyTheirOffer(
        peer: PeerTerms,
        event: JsepEvent.SetRemoteDescription.Apply,
    ) {
        val heard =
            when (val p = proposal) {
                Proposal.None -> heldCandidates()
                // The same offer again keeps what was heard for it; another one replaces it.
                is Proposal.TheirOffer -> if (p.peer.credentials == peer.credentials) p.heard else heldCandidates()
                is Proposal.OurOffer -> {
                    undo(p.announced)
                    if (agreed == Agreed.Nothing) become(PeerConnectionState.New)
                    heldCandidates()
                }
                is Proposal.Provisional -> return applyJsep(event)
            }
        proposal = Proposal.TheirOffer(peer, heard)
        applyJsep(event)
    }

    private suspend fun applyTheirAnswer(
        peer: PeerTerms,
        event: JsepEvent.SetRemoteDescription.Apply,
    ) {
        val announced =
            when (val p = proposal) {
                is Proposal.OurOffer -> p.announced
                is Proposal.Provisional -> if (p.by == Side.Peer) this.announced else null
                Proposal.None, is Proposal.TheirOffer -> null
            } ?: return applyJsep(event)
        val role = ourRoleAgainst(peer)
        if (proposal is Proposal.OurOffer) refuseOtherRestartThan(announced, peer)
        settle(announced, peer, heldCandidates(), role)
        answeredWith(event.type, Side.Peer)
        applyJsep(event)
    }

    /**
     * ICE restarts when the offer says so, and the answer then has new credentials (RFC 9429 section 5.10). A final answer may differ from
     * the provisional one before it, so only the first answer to an offer is held against this. And a peer that has begun anew before the
     * two ever met has new credentials without a restart: while no handshake has completed, that is accepted.
     *
     * @throws WebRtcException for an answer that does not go along, or goes ahead on its own; nothing has changed.
     */
    private suspend fun refuseOtherRestartThan(
        announced: Announced,
        answer: PeerTerms,
    ) {
        when (announced) {
            is Announced.FirstSession -> Unit
            is Announced.Same ->
                if (answer.restartSince(announced.session.peer) && announced.session.wire.onLoop { _, _ -> hasAssociation }) {
                    throw unusable(SdpRejectReason.IceRestartNotOffered)
                }
            is Announced.Restart ->
                if (!answer.restartSince(announced.session.peer)) throw unusable(SdpRejectReason.IceRestartNotAnswered)
        }
    }

    /**
     * The answer names the peer's role, and ours is the other one. One that says nothing keeps the roles there are.
     *
     * @throws WebRtcException for one that leaves the choice to us, which only an offer can (RFC 8842 section 5.3).
     */
    private fun ourRoleAgainst(answer: PeerTerms): DtlsRole {
        val session = agreed
        return when (val declared = answer.setup) {
            is PeerTerms.Declared.As ->
                when (declared.value) {
                    SetupRole.Active -> DtlsRole.Server
                    SetupRole.Passive -> DtlsRole.Client
                    SetupRole.ActPass, SetupRole.HoldConn -> throw unusable(SdpRejectReason.SetupNotAnswered(declared.value))
                }
            PeerTerms.Declared.Not -> if (session is Agreed.Session) session.role else DtlsRole.Client
        }
    }

    private suspend fun rollBack() {
        checkState(Side.Here, SdpType.Rollback)
        (proposal as? Proposal.OurOffer)?.let { undo(it.announced) }
        withdrawn()
    }

    /** What the pending offer began is undone, and the state says so. */
    private fun withdrawn() {
        proposal = Proposal.None
        if (agreed == Agreed.Nothing) become(PeerConnectionState.New)
        applyJsep(JsepEvent.SetLocalDescription.Rollback)
        _negotiation.update { if (it == Negotiation.Closed) it else Negotiation.Stable(it.settled) }
    }

    /**
     * An offer has its answer: what our description [announced] is the session's now, and what the peer said reaches it. The first
     * association starts its handshake; a later exchange that asks for another one is refused, and fails the session (RFC 8842).
     */
    private suspend fun settle(
        announced: Announced,
        peer: PeerTerms,
        heard: HeldCandidates,
        role: DtlsRole,
    ) {
        val before =
            when (announced) {
                is Announced.Same -> agreed
                is Announced.FirstSession -> Agreed.Nothing
                is Announced.Restart -> announced.session
            }
        val demand =
            when (before) {
                Agreed.Nothing -> Demand.None
                is Agreed.Session -> demandOf(before, role, peer.after(before.peer))
            }
        val session =
            when (before) {
                Agreed.Nothing -> Agreed.Session((announced as Announced.FirstSession).wire, announced.generation, role, peer)
                is Agreed.Session ->
                    Agreed.Session(
                        before.wire,
                        announced.generation,
                        if (demand == Demand.None) role else before.role,
                        peer.after(before.peer),
                    )
            }
        val wire = session.wire
        agreed = session
        outgoing.keepOnly(session.generation.credentials.ufrag)
        wire.post { agent.setRemoteCredentials(peer.credentials, peer.icePacing) }
        if (before == Agreed.Nothing) wire.post { secure(role, peer.fingerprints.promised) }
        if (demand is Demand.AnotherAssociation && refusal == Refusal.None) {
            refusal = Refusal.Begun
            wire.post { now -> refuse(demand.reason, now) }
        }
        when (val limit = peer.messageLimit) {
            // A description without a data channel section says nothing about the association and changes nothing.
            PeerTerms.Declared.Not -> Unit
            is PeerTerms.Declared.As -> {
                _peerMessageLimit.value = limit.value
                wire.post { setPeerMessageLimit(limit.value) }
            }
        }
        for (line in peer.candidates) addRemoteCandidate(wire, parsed(line, CandidateGeneration.Tagged(peer.credentials.ufrag)))
        for (held in listOf(early, heard)) held.release { addIfCarried(wire, peer, it) }
    }

    /** What a later description asks of the association there is. */
    private sealed interface Demand {
        data object None : Demand

        /** Something that only another one could give it. */
        class AnotherAssociation(
            val reason: DtlsEnd.Failed,
        ) : Demand
    }

    private suspend fun demandOf(
        before: Agreed.Session,
        role: DtlsRole,
        peer: PeerTerms,
    ): Demand {
        val had = before.peer.tlsId
        val has = peer.tlsId
        return when {
            had is PeerTerms.Declared.As && has is PeerTerms.Declared.As && had.value != has.value ->
                Demand.AnotherAssociation(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity)
            peer.fingerprints != before.peer.fingerprints -> Demand.AnotherAssociation(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity)
            else ->
                when (before.wire.onLoop { _, _ -> changeRole(role) }) {
                    SecuredSlot.RoleChange.Taken -> Demand.None
                    SecuredSlot.RoleChange.Refused -> Demand.AnotherAssociation(DtlsEnd.Failed.Peer.AnotherAssociation.OtherRoles)
                }
        }
    }

    override suspend fun addIceCandidate(candidate: IceTrickle): Outcome<Unit, Ended> =
        negotiationLock.withLock {
            if (finished.isCompleted) return@withLock Outcome.failed(closed().ended())
            when (candidate) {
                is IceTrickle.Candidate -> hear(TrickledCandidate(candidate.section, parsed(candidate.line, candidate.generation)))
                // The agent gives up at its own time and not before, because the peer's checks can show an address that no candidate named
                // (RFC 8863).
                is IceTrickle.EndOfCandidates -> Unit
            }
            Outcome.Ok
        }

    private fun hear(trickled: TrickledCandidate) {
        val p = proposal
        // A candidate for the offer that waits for our answer goes the way of that offer.
        val forTheirOffer = p is Proposal.TheirOffer && trickled.candidate.mayBelongTo(p.peer.credentials.ufrag)
        when (val a = agreed) {
            Agreed.Nothing -> (if (p is Proposal.TheirOffer && forTheirOffer) p.heard else early).hold(trickled)
            is Agreed.Session -> {
                val waits = p is Proposal.TheirOffer && forTheirOffer && p.peer.restartSince(a.peer)
                if (waits) p.heard.hold(trickled)
                // One that names no generation may as well be a late one of the current.
                if (!waits || trickled.candidate.generation == CandidateGeneration.Untagged) addIfCarried(a.wire, a.peer, trickled)
            }
        }
    }

    /** Gives the agent a candidate when it is for the transport that [peer]'s description has the data channel on. */
    private fun addIfCarried(
        wire: Wire,
        peer: PeerTerms,
        trickled: TrickledCandidate,
    ) {
        if (peer.carries(trickled.section)) {
            addRemoteCandidate(wire, trickled.candidate)
        } else {
            report(SessionDiagnostic.RemoteCandidateDiscarded(trickled.candidate.line, CandidateDiscardReason.OtherTransport))
        }
    }

    private fun parsed(
        line: String,
        explicit: CandidateGeneration,
    ): RemoteCandidate {
        val parsed = IceCandidateLine.parseLine(line)
        val onTheLine =
            when (parsed) {
                is CandidateParse.Parsed -> parsed.generation
                is CandidateParse.MdnsHost -> parsed.generation
                CandidateParse.Reject -> CandidateGeneration.Untagged
            }
        return RemoteCandidate(line, parsed, generationOf(explicit, onTheLine))
    }

    /** Gives the agent a remote candidate, after looking its name up if it has one. A line that cannot be read is ignored. */
    private fun addRemoteCandidate(
        wire: Wire,
        trickled: RemoteCandidate,
    ) {
        when (val parsed = trickled.parsed) {
            is CandidateParse.Parsed -> wire.post { agent.addRemoteCandidate(parsed.candidate, trickled.generation) }
            is CandidateParse.MdnsHost ->
                wire.helper({ report(SessionDiagnostic.NameLookupFailed(MdnsHostName(parsed.hostname), it)) }) {
                    when (val lookup = config.mdnsResolver.resolveHostCandidate(parsed)) {
                        is HostCandidateLookup.Found -> wire.post { agent.addRemoteCandidate(lookup.candidate, trickled.generation) }
                        is HostCandidateLookup.NotFound ->
                            report(SessionDiagnostic.NameUnresolved(MdnsHostName(parsed.hostname), lookup.reason))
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

    /** Under the lock, so that nothing of a generation is told after its description was rolled back. */
    private suspend fun tell(
        ufrag: Ufrag,
        trickle: IceTrickle,
    ) = negotiationLock.withLock { outgoing.tell(ufrag, trickle) }

    private suspend fun signal(
        wire: Wire,
        gathered: GatheredCandidate,
        published: PublishedFoundations,
        named: (MdnsAdvertiser, MdnsHostName) -> Unit,
    ) = guarded({
        report(SessionDiagnostic.NameAdvertisingFailed(gathered.candidate.address, it))
    }) { publish(wire, gathered, published, named) }

    /** The candidate is out already, under a name. Whether the name is any good is found out beside the session and only reported. */
    private fun checkInTheBackground(
        wire: Wire,
        advertiser: MdnsAdvertiser,
        name: MdnsHostName,
        address: TransportAddress,
    ) {
        wire.helper({ report(SessionDiagnostic.NameAdvertisingFailed(address, it)) }) {
            when (val check = advertiser.check(name)) {
                is MdnsNameCheck.Doubtful -> report(SessionDiagnostic.HostNameDoubtful(address, name, check.doubt))
                MdnsNameCheck.Answered, MdnsNameCheck.NotChecked -> Unit
            }
        }
    }

    private suspend fun publish(
        wire: Wire,
        gathered: GatheredCandidate,
        published: PublishedFoundations,
        named: (MdnsAdvertiser, MdnsHostName) -> Unit,
    ) {
        when (val publication = publicationOf(gathered, published, named)) {
            is Publication.Send -> {
                val generation = localGenerationOf(gathered.ufrag)
                val line = IceCandidateLine.format(gathered.candidate, generation, publication.privacy)
                val section = MediaSection.ByMid(config.dataChannelMid)
                wire.post { candidateTold(publication.privacy) }
                tell(gathered.ufrag, IceTrickle.Candidate(line, section, generation))
            }
            is Publication.Withhold -> {
                wire.post { candidateWithheld(publication.why) }
                val notice = IceGatheringNotice.HostNameUnavailable(gathered.candidate.address, publication.why)
                report(SessionDiagnostic.CandidateUnavailable(notice))
            }
        }
    }

    /**
     * How a candidate of ours is written (RFC 8828). Its name is answered for before the line exists, because the peer may ask the
     * moment it reads it.
     */
    private suspend fun publicationOf(
        gathered: GatheredCandidate,
        published: PublishedFoundations,
        named: (MdnsAdvertiser, MdnsHostName) -> Unit,
    ): Publication =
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
                val foundation = published.forCandidate(candidate.foundation)
                when (candidate) {
                    is IceCandidate.Host ->
                        when (val advertisement = policy.advertiser.advertise(candidate.address.ip)) {
                            is MdnsAdvertisement.Advertised -> {
                                if (published.isNew(advertisement.name)) named(policy.advertiser, advertisement.name)
                                Publication.Send(CandidatePrivacy.Obfuscated(advertisement.name, foundation))
                            }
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
     * The opaque tokens published in place of the candidates' real foundations, which this stack derives from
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
     * Belongs to the one coroutine that signals a session's candidates, so the map needs no synchronization.
     */
    private class PublishedFoundations {
        private val tokens = HashMap<Foundation, Foundation>()
        private val names = HashSet<MdnsHostName>()

        /** Whether [name] is published for the first time: an address keeps its name through every restart. */
        fun isNew(name: MdnsHostName): Boolean = names.add(name)

        fun forCandidate(foundation: Foundation): Foundation =
            tokens.getOrPut(foundation) {
                val token = SystemEntropy.shared.nextLong().toULong()
                Foundation(token.toString(FOUNDATION_RADIX).padStart(FOUNDATION_DIGITS, '0'))
            }
    }

    /** How this session signals its own candidates: stamped with the generation that gathered them, or bare. */
    private fun localGenerationOf(ufrag: Ufrag): CandidateGeneration =
        when (config.trickleGeneration) {
            TrickleGenerationPolicy.Tagged -> CandidateGeneration.Tagged(ufrag)
            TrickleGenerationPolicy.Untagged -> CandidateGeneration.Untagged
        }

    override suspend fun createDataChannel(config: DataChannelConfig): Outcome<DataChannel, ChannelNotCreated> =
        try {
            Outcome.ok(channelOf(config))
        } catch (e: WebRtcException) {
            Outcome.failed(e.channelNotCreated())
        }

    private suspend fun channelOf(config: DataChannelConfig): DataChannel {
        val channel = SessionChannel(config, connectionState, leaving, memory)
        if (!channelsUp.isCompleted) {
            negotiationLock.withLock {
                toItsEnd {
                    if (finished.isCompleted) throw closed()
                    waitingChannels.add(channel)
                    wanted = Wanted.DataChannel
                    seeWhatIsNeeded()
                }
            }
            return channel
        }
        when (val up = channelsUp.await()) {
            is ChannelsUp.Open -> if (finished.isCompleted) throw closed() else channel.open(up.wire)
            ChannelsUp.Never -> throw closed()
        }
        return channel
    }

    /** It ends the connection also when its caller has been cancelled, and whatever goes wrong in a step of it. */
    override suspend fun close(): Unit =
        toItsEnd {
            leaving.begin()
            giveBack()
        }

    /** Ends the connection as [close] does, but what has arrived stays for the application to read: it has not closed anything. */
    internal suspend fun giveBack(): Unit =
        toItsEnd {
            negotiationLock.withLock {
                jsep.handle(JsepEvent.Close, JSEP_TIME)
                step {
                    when (val current = announced) {
                        null -> Unit
                        is Announced.Same -> (agreed as Agreed.Session).wire.end()
                        is Announced.FirstSession -> current.wire.end()
                        is Announced.Restart -> current.session.wire.end()
                    }
                }
                step {
                    when (val c = certificate) {
                        Certificate.NotMade, is Certificate.WithTheSession -> Unit
                        is Certificate.Coming -> c.key.await().onSuccess { it.close() }
                        is Certificate.AtHand -> c.key.close()
                    }
                }
                certificate = Certificate.NotMade
                over(ConnectionEnd.Closed(Side.Here))
            }
        }

    /** One step of [close]: the next ones are taken whatever it throws. */
    private inline fun step(action: () -> Unit) {
        try {
            action()
        } catch (
            @Suppress("TooGenericExceptionCaught") threw: Throwable,
        ) {
            report(threw)
        }
    }

    private fun restartPolicy(
        wire: Wire,
        generation: IceGeneration,
    ) = RestartPolicy(
        states = connectionState,
        patience = config.lostPathPatience,
        now = { wire.onLoop { _, now -> now } },
        holds = { it !is RestartReason.Silence || wire.onLoop { _, _ -> agent.isSilent } },
        ask = { negotiationLock.withLock { requestIceRestart() } },
    )

    /**
     * Asks for a restart when there is an address to go on from and what carries data, or is to, stands on none that is left. Any other change
     * only has the pair in use checked once more: a signal from the system is a hint and ends nothing. A network that is better with the same
     * addresses does the same for a pair that owes an answer, and for a path that is lost. When the system begins to send by another network than the
     * one the pair stands on, a restart is asked for while the pair still works ([SessionRoutes]).
     *
     * The monitor is the application's. When it throws, watching stops and the session goes on as under [IceRestartPolicy.Manual].
     */
    private suspend fun watchNetwork(
        wire: Wire,
        monitor: NetworkMonitor,
    ) {
        if (monitor !is NetworkImprovements || monitor !is DefaultNetworks) report(SessionDiagnostic.NetworkMonitorTellsAddressesOnly)
        coroutineScope {
            // It is listened to before it is read, or a change between the two would be told to nobody. Only the newest set counts.
            val changes = Channel<List<LocalInterface>>(Channel.CONFLATED)
            launch(start = CoroutineStart.UNDISPATCHED) {
                monitor.changes.collect { changes.send(it) }
                changes.close()
            }
            val first = monitor.interfaces()
            wire.onLoop { host, now -> hasAtFirst(first, host, now) }
            launch { monitor.probeFailures.collect { report(SessionDiagnostic.InterfaceProbeFailed(it)) } }
            launch {
                (monitor as? NetworkImprovements)?.improvements?.collect {
                    val interfaces = monitor.interfaces()
                    wire.onLoop { host, now -> networkIsBetter(interfaces, host, now) }
                }
            }
            launch {
                (monitor as? DefaultNetworks)?.defaultNetwork?.collect { wire.onLoop { _, _ -> defaultIs(it) } }
            }
            for (interfaces in changes) {
                network.networkChanged()
                wire.onLoop { host, now ->
                    agent.hintNetworkChanged()
                    hostHas(interfaces, host, now)
                }
            }
            coroutineContext.cancelChildren()
        }
    }

    /**
     * The next offer restarts ICE, and the application is told that one is owed: only it can carry the descriptions. Whatever replaces the
     * generations there are now settles it, a restart of the peer's as well. Before the first description there is nothing to restart.
     */
    private fun requestIceRestart() {
        val now = listOfNotNull(announced?.generation, (agreed as? Agreed.Session)?.generation)
        unwanted = now.map { it.credentials.ufrag }.toSet()
        seeWhatIsNeeded()
    }

    private fun seeWhatIsNeeded() {
        val current = announced?.generation?.credentials?.ufrag
        val reasons =
            buildSet {
                if (jsep.signalingState != SignalingState.Stable) return@buildSet
                if (wanted == Wanted.DataChannel && agreed == Agreed.Nothing) add(NegotiationNeed.Reason.DataChannel)
                if (current != null && current in unwanted) add(NegotiationNeed.Reason.IceRestart)
            }
        _negotiationNeeded.update {
            when {
                reasons.isEmpty() || finished.isCompleted -> NegotiationNeed.NotNeeded
                it is NegotiationNeed.Needed && it.reasons == reasons -> it
                else -> NegotiationNeed.Needed(reasons)
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ descriptions

    // Apply a JSEP event; a rejected transition is a signaling-API misuse (W3C throws InvalidStateError),
    // modeled as an IllegalStateException carrying the typed JsepError — not a transport failure. The
    // signaling state flow is updated on every accepted change.
    private fun applyJsep(event: JsepEvent) {
        for (output in jsep.handle(event, JSEP_TIME)) {
            when (output) {
                is JsepOutput.Rejected -> throw wrongState(output.error)
                is JsepOutput.SignalingStateChanged -> {
                    // The answer has ended the exchange. A rollback keeps the texts, as the W3C does, but the generation in them may be gone.
                    if (output.to == SignalingState.Stable && event !is JsepEvent.SetLocalDescription.Rollback) {
                        lastOffer = Written.Nothing
                        lastAnswer = Written.Nothing
                    }
                }
                JsepOutput.LocalOfferRolledBack -> report(SessionDiagnostic.LocalOfferRolledBack)
                is JsepOutput.DescriptionApplied -> Unit
            }
        }
    }

    private suspend fun localParams(
        generation: IceGeneration,
        setup: SetupRole,
    ): DataChannelParameters =
        DataChannelParameters(
            iceUfrag = generation.credentials.ufrag.value,
            icePwd = generation.credentials.password.value,
            fingerprint = identity().fingerprint,
            setup = setup,
            mid = config.dataChannelMid,
            // The limit advertised is the one reassembly enforces (RFC 8841 section 6).
            maxMessageSize = advertisedMaxMessageSize(config.sctpConfig.receiveMessageLimit),
            // The same in every description of one association: a changed one asks for a new one (RFC 8842 section 5.5).
            tlsId = identity().tlsId,
            icePacing = config.iceConfig.ta,
        )

    private fun parseOrThrow(sdp: String): SessionDescription =
        when (val result = SessionDescription.parseText(sdp)) {
            is SdpParseResult.Success -> result.description
            is SdpParseResult.Reject -> throw unusable(result.reason)
        }

    private companion object {
        /** 16 lowercase hex digits, well inside RFC 8839 section 5.1's 1 to 32 characters. */
        const val FOUNDATION_RADIX = 16
        const val FOUNDATION_DIGITS = 16

        /** Kept for whoever asks for restarts. There is a handful of kinds, and the newest say the most. */
        const val REASONS = 16

        /** The offer/answer rules ignore the time they are called with. */
        val JSEP_TIME: Instant = Instant.fromEpochSeconds(0)
    }
}

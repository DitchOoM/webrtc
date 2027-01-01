package com.ditchoom.webrtc

import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sctp.datachannel.UnreadMessages
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The [PeerConnection] of a browser: its own does the work, and this gives it the shapes of this library. Like all of a page it runs on one
 * thread.
 *
 * Like a [NativePeerConnection] it lives in [scope]: when that is cancelled, it is closed.
 */
@OptIn(ExternalPeerConnectionImplementation::class)
internal class BrowserPeerConnection(
    private val scope: CoroutineScope,
    private val peer: BrowserPeer,
    private val lostPathPatience: Duration,
) : PeerConnection {
    private sealed interface Life {
        data object Running : Life

        class Over(
            val end: ConnectionEnd,
        ) : Life
    }

    private var life: Life = Life.Running

    private val _connectionState = MutableStateFlow<PeerConnectionState>(PeerConnectionState.New)
    override val connectionState: StateFlow<PeerConnectionState> get() = _connectionState

    private val _negotiation = MutableStateFlow<Negotiation>(Negotiation.Stable(Negotiation.Settled.Nothing))
    override val negotiation: StateFlow<Negotiation> get() = _negotiation

    private val _negotiationNeeded = MutableStateFlow<NegotiationNeed>(NegotiationNeed.NotNeeded)
    override val negotiationNeeded: StateFlow<NegotiationNeed> get() = _negotiationNeeded

    private val _peerMessageLimit = MutableStateFlow<PeerMessageLimit>(PeerMessageLimit.NotYetNegotiated)
    override val peerMessageLimit: StateFlow<PeerMessageLimit> get() = _peerMessageLimit

    private val candidates = Channel<IceTrickle>(Channel.UNLIMITED)
    override val localIceCandidates: ReceiveChannel<IceTrickle> get() = candidates

    /** What the browser has told of the generation it gathers for now. */
    private val gathered = MutableStateFlow<List<GatheredTrickle>>(emptyList())

    override suspend fun setLocalDescriptionWithCandidates(patience: Duration): Outcome<GatheredDescription, NotApplied> =
        setLocalDescription().fold({ withCandidates(it, patience, gathered) }, { Outcome.failed(it) })

    private val arrived = Channel<DataChannel>(Channel.UNLIMITED)
    override val incomingDataChannels: ReceiveChannel<DataChannel> get() = arrived

    private val journal = DiagnosticJournal()
    override val diagnostics: SharedFlow<SessionDiagnostic> get() = journal

    /** What of a generation is still to be told. Some browsers say the end of one, and all of them only that gathering is complete. */
    private sealed interface Untold {
        data object Nothing : Untold

        class TheEndOf(
            val generation: CandidateGeneration,
        ) : Untold
    }

    private var untold: Untold = Untold.Nothing

    private val leaving = Leaving(scope.coroutineContext[Job], journal::write)

    init {
        peer.listen(
            object : BrowserPeerEvents {
                override fun onIceCandidate(
                    line: String,
                    mid: String,
                    index: Int,
                    ufrag: String,
                ) {
                    // a line that names no section is not passed on
                    val trickle = iceTrickleOf(line, mid, index, ufrag).getOrElse { return }
                    untold = if (trickle is IceTrickle.Candidate) Untold.TheEndOf(trickle.generation) else Untold.Nothing
                    candidates.trySend(trickle)
                    gathered.value += GatheredTrickle(ufrag, trickle)
                }

                override fun onGatheringComplete() {
                    val left = untold as? Untold.TheEndOf ?: return
                    untold = Untold.Nothing
                    val end = IceTrickle.EndOfCandidates(left.generation)
                    candidates.trySend(end)
                    gathered.value += GatheredTrickle(end.toInit().usernameFragment.orEmpty(), end)
                }

                override fun onDataChannel(channel: BrowserChannel) {
                    arrived.trySend(made(channel.config, channel))
                }

                override fun onConnectionState(state: String) = became(state)

                override fun onSignalingState() = read()

                override fun onNegotiationNeeded() {
                    if (life == Life.Running) _negotiationNeeded.value = NegotiationNeed.Needed(setOf(NegotiationNeed.Reason.Platform))
                }
            },
        )
    }

    /** Ends the connection when the path stays lost. */
    private var patience: Job = Job()

    /** A browser leaves a connection that has failed as it is for ever; here it ends as one of ours does. */
    private fun lost() {
        val why = PeerConnectionFailureReason.BrowserFailed
        _connectionState.value = PeerConnectionState.Lost(why)
        if (lostPathPatience.isInfinite()) return
        patience =
            scope.launch {
                delay(lostPathPatience)
                over(ConnectionEnd.Failed(why))
            }
    }

    private fun became(state: String) {
        if (life != Life.Running) return
        patience.cancel()
        when (state) {
            "new" -> _connectionState.value = PeerConnectionState.New
            // The browser selects the pair internally and does not show it.
            "connected" -> _connectionState.value = PeerConnectionState.Connected(SelectedPath.Opaque)
            // A restart of ICE can bring it back, as with ours.
            "failed" -> lost()
            "closed" -> over(ConnectionEnd.Closed(Side.Here))
            "disconnected" -> {
                val path = SelectedPath.Opaque
                _connectionState.value = PeerConnectionState.NotAnswering(path, TimeSource.Monotonic.markNow())
            }
            else -> _connectionState.value = PeerConnectionState.Connecting
        }
    }

    /** After every step. The browser's event has no end of its own: the need is over as soon as an exchange is under way. */
    private fun read() {
        if (life != Life.Running) return
        _negotiation.value =
            negotiationOf(
                peer.signalingState,
                currentLocal = peer.description("currentLocalDescription"),
                currentRemote = peer.description("currentRemoteDescription"),
                pendingLocal = peer.description("pendingLocalDescription"),
                pendingRemote = peer.description("pendingRemoteDescription"),
            )
        if (_negotiation.value !is Negotiation.Stable) _negotiationNeeded.value = NegotiationNeed.NotNeeded
        val limit = peer.maxMessageSize
        _peerMessageLimit.value =
            when {
                limit.isInfinite() -> PeerMessageLimit.Unlimited
                limit >= 1.0 -> PeerMessageLimit.Advertised(limit.toLong())
                else -> PeerMessageLimit.NotYetNegotiated
            }
    }

    /**
     * How the connection ended, for a channel that closed without its owner's doing; null when only the channel was closed. A browser has no
     * event for the peer's goodbye: its association is closed, and nothing has failed.
     */
    fun endUnderAChannel(): ConnectionEnd? {
        (life as? Life.Over)?.let { return it.end }
        if (peer.sctpState != "closed") return null
        val state = _connectionState.value
        over(if (state is PeerConnectionState.Lost) ConnectionEnd.Failed(state.why) else ConnectionEnd.Closed(Side.Peer))
        return (life as? Life.Over)?.end
    }

    /** The first end stands. */
    private fun over(end: ConnectionEnd) {
        if (life != Life.Running) return
        life = Life.Over(end)
        patience.cancel()
        candidates.close()
        arrived.close()
        _negotiationNeeded.value = NegotiationNeed.NotNeeded
        _negotiation.value = Negotiation.Closed
        _connectionState.value = end.state()
        for (channel in channels.toList()) channel.connectionOver(end)
        peer.close() // also when the peer has closed: the browser holds on to its half until then
    }

    /** The end of the application's use of it, also when the peer has ended it before. */
    private fun closeHere() {
        over(ConnectionEnd.Closed(Side.Here))
        for (channel in channels) channel.abandon(UnreadMessages.End.GivenBack.Connection)
    }

    private fun checkLive() {
        val l = life
        if (l is Life.Over) throw WebRtcException(l.end.kind())
    }

    /** The error of a call that is about a description of this [type] on this side. */
    private fun refused(
        answer: BrowserAnswer.Refused,
        endpoint: Side,
        type: SdpType,
    ): Nothing {
        checkLive()
        val error = browserErrorOf(answer.name)
        val state = _negotiation.value.state
        val kind =
            when (endpoint) {
                Side.Peer ->
                    WebRtcErrorKind.Peer.UnusableDescription(
                        if (error ==
                            BrowserError.InvalidState
                        ) {
                            SdpRejectReason.OutOfTurn(state, type)
                        } else {
                            SdpRejectReason.RefusedByBrowser
                        },
                    )
                Side.Here ->
                    when (error) {
                        BrowserError.InvalidState ->
                            WebRtcErrorKind.UsedWrongly.WrongState(
                                JsepError.InvalidTransition(state, endpoint, type),
                            )
                        BrowserError.InvalidModification -> WebRtcErrorKind.UsedWrongly.WrongState(JsepError.NotOurDescription)
                        else -> WebRtcErrorKind.UsedWrongly.RefusedByBrowser(error)
                    }
            }
        throw WebRtcException(kind, BrowserRefusal(answer))
    }

    /** A promise cannot be taken back, so a caller that is cancelled still learns what came of it. */
    private suspend fun toItsEnd(call: suspend () -> BrowserAnswer): BrowserAnswer {
        lateinit var answer: BrowserAnswer
        try {
            withContext(NonCancellable) { answer = call() }
        } catch (_: CancellationException) {
            // The caller's, on the way back.
        }
        return answer
    }

    private suspend fun step(
        endpoint: Side,
        type: SdpType,
        call: suspend () -> BrowserAnswer,
    ): String {
        checkLive()
        when (val answer = toItsEnd(call)) {
            is BrowserAnswer.Refused -> refused(answer, endpoint, type)
            is BrowserAnswer.Done -> {
                checkLive() // it was closed meanwhile, and a browser's promise then never says so
                read()
                return answer.text
            }
        }
    }

    private val channels = ArrayList<BrowserDataChannel>()

    init {
        leaving.atItsBeginning(::closeHere)
    }

    private fun made(
        config: DataChannelConfig,
        channel: BrowserChannel,
    ): BrowserDataChannel {
        channels.removeAll { it.isGone }
        return BrowserDataChannel(config, channel, this).also { channels += it }
    }

    override suspend fun createDataChannel(config: DataChannelConfig): Outcome<DataChannel, ChannelNotCreated> =
        try {
            checkLive()
            val channel =
                try {
                    peer.createDataChannel(config)
                } catch (e: BrowserRefusal) {
                    throw WebRtcException(WebRtcErrorKind.UsedWrongly.RefusedByBrowser(browserErrorOf(e.answer.name)), e)
                }
            Outcome.ok(made(config, channel))
        } catch (e: WebRtcException) {
            Outcome.failed(e.channelNotCreated())
        }

    override suspend fun createOffer(): Outcome<Description.Offer, NotWritten> =
        try {
            Outcome.ok(Description.Offer(step(Side.Here, SdpType.Offer) { peer.createOffer() }))
        } catch (e: WebRtcException) {
            Outcome.failed(e.notWritten())
        }

    override suspend fun createAnswer(): Outcome<Description.Answer, NotWritten> =
        try {
            Outcome.ok(Description.Answer(step(Side.Here, SdpType.Answer) { peer.createAnswer() }))
        } catch (e: WebRtcException) {
            Outcome.failed(e.notWritten())
        }

    override suspend fun setLocalDescription(): Outcome<Description, NotApplied> =
        try {
            val type = if (_negotiation.value is Negotiation.HaveRemoteOffer) SdpType.Answer else SdpType.Offer
            step(Side.Here, type) { peer.setLocalDescription() }
            val applied = peer.description("localDescription") as? BrowserText.Of ?: throw WebRtcException(NOTHING_APPLIED)
            Outcome.ok(if (applied.type == SdpType.Offer.token) Description.Offer(applied.sdp) else Description.Answer(applied.sdp))
        } catch (e: WebRtcException) {
            Outcome.failed(e.notApplied())
        }

    override suspend fun setLocalDescription(description: Description): Outcome<Unit, NotApplied> =
        try {
            val type = description.type.sdpType
            step(Side.Here, type) { peer.setLocalDescription(type.token, description.sdp) }
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.notApplied())
        }

    override suspend fun setRemoteDescription(description: Description): Outcome<Unit, RemoteNotApplied> =
        try {
            val type = description.type.sdpType
            step(Side.Peer, type) { peer.setRemoteDescription(type.token, description.sdp) }
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.remoteNotApplied())
        }

    override suspend fun rollback(): Outcome<Unit, NotApplied> =
        try {
            step(Side.Here, SdpType.Rollback) { peer.setLocalDescription(SdpType.Rollback.token, "") }
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.notApplied())
        }

    override suspend fun addIceCandidate(candidate: IceTrickle): Outcome<Unit, Ended> =
        try {
            checkLive()
            val init = candidate.toInit()
            val answer =
                peer.addIceCandidate(init.candidate, init.sdpMid.orEmpty(), init.sdpMLineIndex ?: NONE, init.usernameFragment.orEmpty())
            if (answer is BrowserAnswer.Refused) {
                checkLive() // refused because it was closed meanwhile: that is the answer
                // Otherwise it is ignored, as a line that cannot be read is in our own stack: it does not end anything, and diagnostics tell.
                journal.write(SessionDiagnostic.RemoteCandidateDiscarded(init.candidate, CandidateDiscardReason.RefusedByBrowser))
            }
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.ended())
        }

    override suspend fun restartIce() {
        if (life == Life.Running) peer.restartIce()
    }

    override suspend fun close() = leaving.begin()

    private companion object {
        const val NONE = -1
        val NOTHING_APPLIED = WebRtcErrorKind.UsedWrongly.RefusedByBrowser(BrowserError.Other)
    }
}

/** @throws WebRtcException when the browser does not make the peer it is asked for, because of an ICE server it cannot read for example. */
internal fun browserPeerConnection(
    scope: CoroutineScope,
    lostPathPatience: Duration,
    peer: () -> BrowserPeer,
): PeerConnection =
    try {
        BrowserPeerConnection(scope, peer(), lostPathPatience)
    } catch (e: BrowserRefusal) {
        throw WebRtcException(WebRtcErrorKind.UsedWrongly.RefusedByBrowser(browserErrorOf(e.answer.name)), e)
    }

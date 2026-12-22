package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sdp.DescriptionEndpoint
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The [RtcPeerConnection] of a browser: its own does the work, and this gives it the shapes of this library. Like all of a page it runs on one
 * thread.
 *
 * Like a [NativePeerConnection] it lives in [scope]: when that is cancelled, it is closed.
 */
@OptIn(ExternalRtcPeerConnectionImplementation::class)
internal class BrowserPeerConnection(
    scope: CoroutineScope,
    private val peer: BrowserPeer,
) : RtcPeerConnection {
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

    private val arrived = Channel<DataChannel>(Channel.UNLIMITED)
    override val incomingDataChannels: ReceiveChannel<DataChannel> get() = arrived

    override val diagnostics: SharedFlow<SessionDiagnostic> = DiagnosticJournal()

    /** What of a generation is still to be told. Some browsers say the end of one, and all of them only that gathering is complete. */
    private sealed interface Untold {
        data object Nothing : Untold

        class TheEndOf(
            val generation: CandidateGeneration,
        ) : Untold
    }

    private var untold: Untold = Untold.Nothing

    private val inScope =
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                closeHere()
            }
        }

    init {
        peer.listen(
            object : BrowserPeerEvents {
                override fun onIceCandidate(
                    line: String,
                    mid: String,
                    index: Int,
                    ufrag: String,
                ) {
                    val trickle = iceTrickleOf(line, mid, index, ufrag)
                    untold = if (trickle is IceTrickle.Candidate) Untold.TheEndOf(trickle.generation) else Untold.Nothing
                    candidates.trySend(trickle)
                }

                override fun onGatheringComplete() {
                    val left = untold as? Untold.TheEndOf ?: return
                    untold = Untold.Nothing
                    candidates.trySend(IceTrickle.EndOfCandidates(left.generation))
                }

                override fun onDataChannel(channel: BrowserChannel) {
                    arrived.trySend(BrowserDataChannel(channel.config, channel, this@BrowserPeerConnection))
                }

                override fun onConnectionState(state: String) = became(state)

                override fun onSignalingState() = read()

                override fun onNegotiationNeeded() {
                    if (life == Life.Running) _negotiationNeeded.value = NegotiationNeed.Needed(setOf(NegotiationNeed.Reason.Platform))
                }
            },
        )
    }

    private fun became(state: String) {
        if (life != Life.Running) return
        when (state) {
            "new" -> _connectionState.value = PeerConnectionState.New
            // The browser selects the pair internally and does not show it.
            "connected" -> _connectionState.value = PeerConnectionState.Connected(SelectedPath.Opaque)
            // A restart of ICE can bring it back, as with ours.
            "failed" -> _connectionState.value = PeerConnectionState.Failed(PeerConnectionFailureReason.BrowserFailed)
            "closed" -> over(ConnectionEnd.ClosedHere)
            // "disconnected" routinely recovers to "connected", so it is no end.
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
        over(if (state is PeerConnectionState.Failed) ConnectionEnd.Failed(state.reason) else ConnectionEnd.ClosedByPeer)
        return (life as? Life.Over)?.end
    }

    /** The first end stands. */
    private fun over(end: ConnectionEnd) {
        if (life != Life.Running) return
        life = Life.Over(end)
        inScope.cancel()
        candidates.close()
        arrived.close()
        _negotiationNeeded.value = NegotiationNeed.NotNeeded
        _negotiation.value = Negotiation.Closed
        _connectionState.value = end.state()
        peer.close() // also when the peer has closed: the browser holds on to its half until then
    }

    private fun closeHere() = over(ConnectionEnd.ClosedHere)

    private fun checkLive() {
        val l = life
        if (l is Life.Over) throw WebRtcException(l.end.kind())
    }

    /** The error of a call that is about a description of this [type] on this side. */
    private fun refused(
        answer: BrowserAnswer.Refused,
        endpoint: DescriptionEndpoint,
        type: SdpType,
    ): Nothing {
        checkLive()
        val kind =
            when (val error = browserErrorOf(answer.name)) {
                BrowserError.InvalidState ->
                    WebRtcErrorKind.UsedWrongly.WrongState(JsepError.InvalidTransition(_negotiation.value.state, endpoint, type))
                BrowserError.InvalidModification -> WebRtcErrorKind.UsedWrongly.WrongState(JsepError.NotOurDescription)
                else -> WebRtcErrorKind.UsedWrongly.RefusedByBrowser(error)
            }
        throw WebRtcException(kind, BrowserRefusal(answer))
    }

    private suspend fun step(
        endpoint: DescriptionEndpoint,
        type: SdpType,
        call: suspend () -> BrowserAnswer,
    ): String {
        checkLive()
        when (val answer = call()) {
            is BrowserAnswer.Refused -> refused(answer, endpoint, type)
            is BrowserAnswer.Done -> {
                checkLive() // it was closed meanwhile, and a browser's promise then never says so
                read()
                return answer.text
            }
        }
    }

    override suspend fun createDataChannel(config: DataChannelConfig): DataChannel {
        checkLive()
        val channel =
            try {
                peer.createDataChannel(config)
            } catch (e: BrowserRefusal) {
                throw WebRtcException(WebRtcErrorKind.UsedWrongly.RefusedByBrowser(browserErrorOf(e.answer.name)), e)
            }
        return BrowserDataChannel(config, channel, this)
    }

    override suspend fun createOffer(): Description.Offer =
        Description.Offer(step(DescriptionEndpoint.Local, SdpType.Offer) { peer.createOffer() })

    override suspend fun createAnswer(): Description.Answer =
        Description.Answer(step(DescriptionEndpoint.Local, SdpType.Answer) { peer.createAnswer() })

    override suspend fun setLocalDescription(): Description {
        val type = if (_negotiation.value is Negotiation.HaveRemoteOffer) SdpType.Answer else SdpType.Offer
        step(DescriptionEndpoint.Local, type) { peer.setLocalDescription() }
        val applied = peer.description("localDescription") as? BrowserText.Of ?: throw WebRtcException(NOTHING_APPLIED)
        return if (applied.type == SdpType.Offer.token) Description.Offer(applied.sdp) else Description.Answer(applied.sdp)
    }

    override suspend fun setLocalDescription(description: Description) {
        val type = description.type.sdpType
        step(DescriptionEndpoint.Local, type) { peer.setLocalDescription(type.token, description.sdp) }
    }

    override suspend fun setRemoteDescription(description: Description) {
        val type = description.type.sdpType
        step(DescriptionEndpoint.Remote, type) { peer.setRemoteDescription(type.token, description.sdp) }
    }

    override suspend fun rollback() {
        step(DescriptionEndpoint.Local, SdpType.Rollback) { peer.setLocalDescription(SdpType.Rollback.token, "") }
    }

    override suspend fun addIceCandidate(candidate: IceTrickle) {
        checkLive()
        val ufrag = (candidate.generation as? CandidateGeneration.Tagged)?.ufrag ?: Ufrag("")
        val answer =
            when (candidate) {
                is IceTrickle.Candidate -> {
                    val mid = (candidate.section as? MediaSection.ByMid)?.mid?.value.orEmpty()
                    val index = (candidate.section as? MediaSection.ByIndex)?.index ?: NONE
                    peer.addIceCandidate(candidate.line, mid, index, ufrag.value)
                }
                // An empty line ends the generation, in every section when none is named.
                is IceTrickle.EndOfCandidates -> peer.addIceCandidate("", "", NONE, ufrag.value)
            }
        if (answer is BrowserAnswer.Refused) {
            checkLive()
            throw WebRtcException(WebRtcErrorKind.UsedWrongly.RefusedByBrowser(browserErrorOf(answer.name)), BrowserRefusal(answer))
        }
    }

    override suspend fun restartIce() {
        if (life == Life.Running) peer.restartIce()
    }

    override suspend fun close() = closeHere()

    private companion object {
        const val NONE = -1
        val NOTHING_APPLIED = WebRtcErrorKind.UsedWrongly.RefusedByBrowser(BrowserError.Other)
    }
}

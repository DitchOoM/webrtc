package com.ditchoom.webrtc.samples

import com.ditchoom.webrtc.Description
import com.ditchoom.webrtc.NegotiationNeed
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.WebRtcErrorKind
import com.ditchoom.webrtc.WebRtcException
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The W3C "perfect negotiation" pattern: either side may ask for a new exchange at any time. When both do at once, the impolite one's offer
 * wins. Runs in [scope], which must be confined to one thread, as a page's or a main thread's is.
 */
class PerfectNegotiation(
    private val pc: PeerConnection,
    private val signaling: Signaling,
    private val polite: Boolean,
    scope: CoroutineScope,
) {
    private var makingOffer = false
    private var ignoringOffer = false

    init {
        scope.launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }
        scope.launch { pc.negotiationNeeded.collect { if (it is NegotiationNeed.Needed) unlessOver { offer() } } }
        scope.launch { signaling.receiveEach { unlessOver { hear(it) } } }
    }

    private suspend fun offer() {
        makingOffer = true
        try {
            signaling.send(pc.setLocalDescription())
        } catch (e: WebRtcException) {
            if (e.kind !is WebRtcErrorKind.UsedWrongly.WrongState) throw e // the peer's offer was quicker, and is being answered
        } finally {
            makingOffer = false
        }
    }

    private suspend fun hear(signal: Signal) {
        when (signal) {
            is Signal.Describe -> hear(signal.description)
            is Signal.Trickle -> if (!ignoringOffer) pc.addIceCandidate(signal.candidate)
        }
    }

    private suspend fun hear(description: Description) {
        val isOffer = description is Description.Offer
        val collision = isOffer && (makingOffer || pc.negotiation.value.state != SignalingState.Stable)
        ignoringOffer = !polite && collision
        if (ignoringOffer) return
        pc.setRemoteDescription(description)
        if (isOffer) signaling.send(pc.setLocalDescription())
    }
}

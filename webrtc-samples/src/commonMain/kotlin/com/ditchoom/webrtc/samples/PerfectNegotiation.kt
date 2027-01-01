package com.ditchoom.webrtc.samples

import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.Description
import com.ditchoom.webrtc.NegotiationNeed
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.WrongState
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
        scope.launch { pc.negotiationNeeded.collect { if (it is NegotiationNeed.Needed) offer() } }
        scope.launch { signaling.receiveEach { hear(it) } }
    }

    private suspend fun offer() {
        makingOffer = true
        try {
            // A refused offer is no mistake here: the peer's was quicker, and is being answered.
            unlessOver {
                signaling
                    .sendMade(
                        pc.setLocalDescription(),
                    ).fold({ Outcome.Ok }, { why -> if (why is WrongState) Outcome.Ok else Outcome.failed(why) })
            }
        } finally {
            makingOffer = false
        }
    }

    private suspend fun hear(signal: Signal) {
        when (signal) {
            is Signal.Describe -> hear(signal.description)
            is Signal.Trickle -> if (!ignoringOffer) unlessOver { pc.addIceCandidate(signal.candidate) }
            is Signal.Unreadable -> println("a signal was not used: ${signal.why}")
        }
    }

    private suspend fun hear(description: Description) {
        val isOffer = description is Description.Offer
        val collision = isOffer && (makingOffer || pc.negotiation.value.state != SignalingState.Stable)
        ignoringOffer = !polite && collision
        if (ignoringOffer) return
        unlessOver {
            pc.setRemoteDescription(description).fold(
                { if (isOffer) signaling.sendMade(pc.setLocalDescription()) else Outcome.Ok },
                { Outcome.failed(it) },
            )
        }
    }
}

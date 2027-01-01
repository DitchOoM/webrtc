package com.ditchoom.webrtc.samples

import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.NegotiationNeed
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.WebRtcFailure
import com.ditchoom.webrtc.createDataChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A call and its first channel. */
class Call(
    val pc: PeerConnection,
    val chat: DataChannel,
)

/**
 * Trickle ICE (RFC 8838) over a [signaling] that stays open as long as the call does: nothing waits until all is known, and when the phone goes from
 * Wi-Fi to mobile the two sides find each other again. The side that answers is [EchoServer]. When both sides may offer, take [PerfectNegotiation].
 */
suspend fun callAndStay(
    scope: CoroutineScope,
    webRtc: WebRtc,
    signaling: Signaling,
): Outcome<Call, WebRtcFailure> {
    val pc = webRtc.peerConnection().getOrElse { return Outcome.failed(it) }

    // Each address of this side goes as soon as it is known, and the peer tries it while the next one is still looked for.
    scope.launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }

    // The first offer, and another one whenever the way has to be found anew: after restartIce(), which IceRestartPolicy calls for you.
    scope.launch {
        pc.negotiationNeeded.collect { need ->
            if (need is NegotiationNeed.Needed) unlessOver { signaling.sendMade(pc.setLocalDescription()) }
        }
    }

    // What the peer says, in any order: a candidate that overtakes its description is kept for it.
    scope.launch {
        signaling.receiveEach { signal ->
            unlessOver {
                when (signal) {
                    is Signal.Describe -> pc.setRemoteDescription(signal.description)
                    is Signal.Trickle -> pc.addIceCandidate(signal.candidate)
                    is Signal.Unreadable -> Outcome.Ok
                }
            }
        }
    }

    val chat = pc.createDataChannel("chat").getOrElse { return Outcome.failed(it) }
    return Outcome.ok(Call(pc, chat))
}

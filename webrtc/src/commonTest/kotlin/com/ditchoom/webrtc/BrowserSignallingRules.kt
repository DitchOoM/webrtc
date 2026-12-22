package com.ditchoom.webrtc

import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.sdp.SignalingState.Closed
import com.ditchoom.webrtc.sdp.SignalingState.HaveLocalOffer
import com.ditchoom.webrtc.sdp.SignalingState.HaveLocalPrAnswer
import com.ditchoom.webrtc.sdp.SignalingState.HaveRemoteOffer
import com.ditchoom.webrtc.sdp.SignalingState.HaveRemotePrAnswer
import com.ditchoom.webrtc.sdp.SignalingState.Stable

/** A call that depends on the signalling state. */
internal enum class SignallingCall {
    CreateOffer,
    CreateAnswer,
    SetLocalOffer,
    SetLocalPrAnswer,
    SetLocalAnswer,
    SetLocalRollback,
    SetRemoteOffer,
    SetRemotePrAnswer,
    SetRemoteAnswer,
    SetRemoteRollback,
}

/** What a browser does with a [SignallingCall]. */
internal sealed interface SignallingOutcome {
    /** The state after it. */
    class Accepted(
        val state: SignalingState,
    ) : SignallingOutcome

    /** `InvalidStateError`, and nothing has changed. */
    data object InvalidState : SignallingOutcome
}

/**
 * The W3C's WebRTC 1.0 as a table: `createOffer`, `createAnswer` and "set the session description", with RFC 9429 sections 5.5 and 5.6 for
 * offers and answers. It is data without any of this library's own rules, so that a test can hold a real browser against it as well.
 *
 * `setRemoteDescription(offer)` in have-local-offer rolls the local offer back first.
 */
internal object BrowserSignallingRules {
    val states: List<SignalingState> = listOf(Stable, HaveLocalOffer, HaveRemoteOffer, HaveLocalPrAnswer, HaveRemotePrAnswer, Closed)

    fun outcome(
        state: SignalingState,
        call: SignallingCall,
    ): SignallingOutcome = accepted[state to call]?.let { SignallingOutcome.Accepted(it) } ?: SignallingOutcome.InvalidState

    private val accepted: Map<Pair<SignalingState, SignallingCall>, SignalingState> =
        mapOf(
            (Stable to SignallingCall.CreateOffer) to Stable,
            (Stable to SignallingCall.SetLocalOffer) to HaveLocalOffer,
            (Stable to SignallingCall.SetRemoteOffer) to HaveRemoteOffer,
            (HaveLocalOffer to SignallingCall.CreateOffer) to HaveLocalOffer,
            (HaveLocalOffer to SignallingCall.SetLocalOffer) to HaveLocalOffer,
            (HaveLocalOffer to SignallingCall.SetLocalRollback) to Stable,
            (HaveLocalOffer to SignallingCall.SetRemoteOffer) to HaveRemoteOffer,
            (HaveLocalOffer to SignallingCall.SetRemotePrAnswer) to HaveRemotePrAnswer,
            (HaveLocalOffer to SignallingCall.SetRemoteAnswer) to Stable,
            (HaveLocalOffer to SignallingCall.SetRemoteRollback) to Stable,
            (HaveRemoteOffer to SignallingCall.CreateAnswer) to HaveRemoteOffer,
            (HaveRemoteOffer to SignallingCall.SetLocalPrAnswer) to HaveLocalPrAnswer,
            (HaveRemoteOffer to SignallingCall.SetLocalAnswer) to Stable,
            (HaveRemoteOffer to SignallingCall.SetLocalRollback) to Stable,
            (HaveRemoteOffer to SignallingCall.SetRemoteOffer) to HaveRemoteOffer,
            (HaveRemoteOffer to SignallingCall.SetRemoteRollback) to Stable,
            (HaveLocalPrAnswer to SignallingCall.CreateAnswer) to HaveLocalPrAnswer,
            (HaveLocalPrAnswer to SignallingCall.SetLocalPrAnswer) to HaveLocalPrAnswer,
            (HaveLocalPrAnswer to SignallingCall.SetLocalAnswer) to Stable,
            (HaveRemotePrAnswer to SignallingCall.SetRemotePrAnswer) to HaveRemotePrAnswer,
            (HaveRemotePrAnswer to SignallingCall.SetRemoteAnswer) to Stable,
        )
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.sdp.SignalingState.Closed
import com.ditchoom.webrtc.sdp.SignalingState.HaveLocalOffer
import com.ditchoom.webrtc.sdp.SignalingState.HaveLocalPrAnswer
import com.ditchoom.webrtc.sdp.SignalingState.HaveRemoteOffer
import com.ditchoom.webrtc.sdp.SignalingState.HaveRemotePrAnswer
import com.ditchoom.webrtc.sdp.SignalingState.Stable

/** What a browser does with a call. */
internal sealed interface SignallingOutcome {
    /** The state after it. */
    class Accepted(
        val state: SignalingState,
    ) : SignallingOutcome

    /** `InvalidStateError`, and nothing has changed. */
    data object InvalidState : SignallingOutcome
}

/**
 * A call of `RTCPeerConnection` that depends on the signalling state: where it is accepted and what the state is then. Everywhere else it is
 * an `InvalidStateError`. [section] and [says] are where that is written: "W3C" is WebRTC 1.0, the Recommendation of 13 March 2025.
 *
 * It is data without any of this library's own rules, so that a test can hold a real browser against it as well.
 */
internal enum class SignallingCall(
    val section: String,
    val says: String,
    vararg accepted: Pair<SignalingState, SignalingState>,
) {
    CreateOffer(
        "W3C 4.4.2, create an offer",
        "If connection.[[SignalingState]] is neither \"stable\" nor \"have-local-offer\", return a promise rejected with a newly created " +
            "InvalidStateError.",
        Stable to Stable,
        HaveLocalOffer to HaveLocalOffer,
    ),
    CreateAnswer(
        "W3C 4.4.2, create an answer",
        "If connection.[[SignalingState]] is neither \"have-remote-offer\" nor \"have-local-pranswer\", return a promise rejected with a " +
            "newly created InvalidStateError.",
        HaveRemoteOffer to HaveRemoteOffer,
        HaveLocalPrAnswer to HaveLocalPrAnswer,
    ),

    /** Without a description: "offer" in the first two and in have-remote-pranswer, where making one is refused; else "answer". */
    SetLocalByState(
        "W3C 4.4.2, setLocalDescription",
        "\"offer\" if not present and connection.[[SignalingState]] is either \"stable\", \"have-local-offer\", or " +
            "\"have-remote-pranswer\"; otherwise \"answer\".",
        Stable to HaveLocalOffer,
        HaveLocalOffer to HaveLocalOffer,
        HaveRemoteOffer to Stable,
        HaveLocalPrAnswer to Stable,
    ),
    SetLocalOffer(
        "RFC 9429 5.5",
        "If the type is \"offer\", the PeerConnection state MUST be either \"stable\" or \"have-local-offer\".",
        Stable to HaveLocalOffer,
        HaveLocalOffer to HaveLocalOffer,
    ),
    SetLocalPrAnswer(
        "RFC 9429 5.5",
        "If the type is \"pranswer\" or \"answer\", the PeerConnection state MUST be either \"have-remote-offer\" or " +
            "\"have-local-pranswer\".",
        HaveRemoteOffer to HaveLocalPrAnswer,
        HaveLocalPrAnswer to HaveLocalPrAnswer,
    ),
    SetLocalAnswer(
        "RFC 9429 5.5",
        "If the type is \"pranswer\" or \"answer\", the PeerConnection state MUST be either \"have-remote-offer\" or " +
            "\"have-local-pranswer\".",
        HaveRemoteOffer to Stable,
        HaveLocalPrAnswer to Stable,
    ),

    /** RFC 9429 section 5.7 would allow it after a provisional answer; the W3C does not. */
    SetLocalRollback(
        "W3C 4.4.1.4, step 2",
        "If description.type is \"rollback\" and connection.[[SignalingState]] is either \"stable\", \"have-local-pranswer\", or " +
            "\"have-remote-pranswer\", then reject p with a newly created InvalidStateError and abort these steps.",
        HaveLocalOffer to Stable,
        HaveRemoteOffer to Stable,
    ),

    /**
     * RFC 9429 section 5.6 has it in stable and have-remote-offer. In have-local-offer the W3C rolls ours back first; after a provisional
     * answer that rollback is refused, and so is the offer.
     */
    SetRemoteOffer(
        "W3C 4.4.2, setRemoteDescription",
        "If description.type is \"offer\" and is invalid for the current connection.[[SignalingState]] [...] Let p be the result of " +
            "setting the local session description indicated by {type: \"rollback\"}.",
        Stable to HaveRemoteOffer,
        HaveLocalOffer to HaveRemoteOffer,
        HaveRemoteOffer to HaveRemoteOffer,
    ),
    SetRemotePrAnswer(
        "RFC 9429 5.6",
        "If the type is \"pranswer\" or \"answer\", the PeerConnection state MUST be either \"have-local-offer\" or " +
            "\"have-remote-pranswer\".",
        HaveLocalOffer to HaveRemotePrAnswer,
        HaveRemotePrAnswer to HaveRemotePrAnswer,
    ),
    SetRemoteAnswer(
        "RFC 9429 5.6",
        "If the type is \"pranswer\" or \"answer\", the PeerConnection state MUST be either \"have-local-offer\" or " +
            "\"have-remote-pranswer\".",
        HaveLocalOffer to Stable,
        HaveRemotePrAnswer to Stable,
    ),
    SetRemoteRollback(
        "RFC 9429 5.7",
        "The effect of rollback MUST be the same regardless of whether setLocalDescription or setRemoteDescription is called.",
        HaveLocalOffer to Stable,
        HaveRemoteOffer to Stable,
    ),

    /** Whether there is a remote description is no matter of the state alone: see [needsRemoteDescription]. */
    AddIceCandidate(
        "W3C 4.4.2, addIceCandidate",
        "If remoteDescription is null return a promise rejected with a newly created InvalidStateError.",
        Stable to Stable,
        HaveLocalOffer to HaveLocalOffer,
        HaveRemoteOffer to HaveRemoteOffer,
        HaveLocalPrAnswer to HaveLocalPrAnswer,
        HaveRemotePrAnswer to HaveRemotePrAnswer,
    ),

    /** Its steps have no refusal at all, not even on a closed connection. */
    RestartIce(
        "W3C 4.4.2, restartIce",
        "Empty connection.[[LocalIceCredentialsToReplace]], and populate it with all ICE credentials [...] Update the negotiation-needed " +
            "flag for connection.",
        Stable to Stable,
        HaveLocalOffer to HaveLocalOffer,
        HaveRemoteOffer to HaveRemoteOffer,
        HaveLocalPrAnswer to HaveLocalPrAnswer,
        HaveRemotePrAnswer to HaveRemotePrAnswer,
        Closed to Closed,
    ),
    CreateDataChannel(
        "W3C 6.1, createDataChannel",
        "If connection.[[IsClosed]] is true, throw an InvalidStateError.",
        Stable to Stable,
        HaveLocalOffer to HaveLocalOffer,
        HaveRemoteOffer to HaveRemoteOffer,
        HaveLocalPrAnswer to HaveLocalPrAnswer,
        HaveRemotePrAnswer to HaveRemotePrAnswer,
    ),
    Close(
        "W3C 4.4.2, close the connection",
        "If connection.[[IsClosed]] is true, abort these steps. [...] Set connection.[[SignalingState]] to \"closed\".",
        Stable to Closed,
        HaveLocalOffer to Closed,
        HaveRemoteOffer to Closed,
        HaveLocalPrAnswer to Closed,
        HaveRemotePrAnswer to Closed,
        Closed to Closed,
    ),
    ;

    /** Refused with the same error while no description of the peer's has been applied. This library keeps such a candidate instead. */
    val needsRemoteDescription: Boolean get() = this == AddIceCandidate

    private val accepted = accepted.toMap()

    /**
     * What is refused in [Closed] by "chain an operation" (W3C 4.4.1.2): "If connection.[[IsClosed]] is true, return a promise rejected with
     * a newly created InvalidStateError."
     */
    fun outcomeIn(state: SignalingState): SignallingOutcome =
        accepted[state]?.let { SignallingOutcome.Accepted(it) } ?: SignallingOutcome.InvalidState
}

/** What a browser does with a description whose content is wrong. */
internal enum class ContentOutcome {
    /** `InvalidModificationError`: a local text that was not written for this moment. */
    InvalidModification,

    /** An `RTCError` for text that is not SDP, `InvalidAccessError` or `OperationError` for what does not fit. */
    Refused,
}

/** The rules on what is in a description. They come after the state: a text that cannot come now is refused for that. */
internal enum class ContentRule(
    val section: String,
    val says: String,
    val outcome: ContentOutcome,
) {
    LocalOfferChanged(
        "W3C 4.4.2, setLocalDescription",
        "If type is \"offer\", and sdp is not the empty string and not equal to connection.[[LastCreatedOffer]], then return a promise " +
            "rejected with a newly created InvalidModificationError",
        ContentOutcome.InvalidModification,
    ),
    LocalOfferNotTheLastOne(LocalOfferChanged.section, LocalOfferChanged.says, ContentOutcome.InvalidModification),
    LocalAnswerChanged(
        "W3C 4.4.2, setLocalDescription",
        "If type is \"answer\" or \"pranswer\", and sdp is not the empty string and not equal to connection.[[LastCreatedAnswer]], then " +
            "return a promise rejected with a newly created InvalidModificationError",
        ContentOutcome.InvalidModification,
    ),
    RemoteTextIsNoSdp(
        "W3C 4.4.1.4",
        "If the content of description is not valid SDP syntax, then reject p with an RTCError (with errorDetail set to " +
            "\"sdp-syntax-error\"",
        ContentOutcome.Refused,
    ),
    RemoteWithoutCredentials(
        "RFC 9429 5.8.3",
        "For each \"m=\" section, valid values for each of the mandatory-to-use features [...] MUST be present [...] ICE ufrag and " +
            "password values",
        ContentOutcome.Refused,
    ),
    AnswerLeavesTheRoleOpen(
        "RFC 9429 5.8.3 and RFC 8842 5.3",
        "A DTLS setup value, which MUST be set according to the rules specified in [RFC5763], Section 5",
        ContentOutcome.Refused,
    ),
    AnswerDoesNotRestart(
        "RFC 9429 5.10",
        "If the current local description indicates an ICE restart but neither the ICE ufrag nor the password has changed from the " +
            "previous remote description [...], generate an error.",
        ContentOutcome.Refused,
    ),
    AnswerRestartsByItself(
        "RFC 9429 5.10",
        "If the description is of type \"answer\" or \"pranswer\", then check to see if the current local description is an ICE restart, " +
            "and if not, generate an error.",
        ContentOutcome.Refused,
    ),
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.sctp.association.SctpFailureReason
import com.ditchoom.webrtc.sctp.datachannel.DataChannelOpenRefusal
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedReason
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpRejectReason

/**
 * The one exception of this library, on every platform. [kind] says whose matter it is, and in it what exactly happened:
 *
 * ```
 * try {
 *     channel.send(message)
 * } catch (e: WebRtcException) {
 *     when (e.kind) {
 *         is WebRtcErrorKind.UsedWrongly -> report(e)        // a mistake in the application
 *         is WebRtcErrorKind.Network -> pc.restartIce()      // may work again
 *         is WebRtcErrorKind.Peer -> showThatTheyLeft()
 *         WebRtcErrorKind.ClosedHere -> Unit                 // we are leaving ourselves
 *         is WebRtcErrorKind.Internal -> report(e)
 *     }
 * }
 * ```
 *
 * A call that throws it has done nothing: a description is not applied, a message is not sent.
 */
public class WebRtcException internal constructor(
    public val kind: WebRtcErrorKind,
    cause: Throwable? = null,
) : Exception(kind.toString(), cause)

/** Whose matter a [WebRtcException] is. */
public sealed interface WebRtcErrorKind {
    /** The application asked for what cannot be had now, or gave what cannot be used. */
    public sealed interface UsedWrongly : WebRtcErrorKind {
        /** Not in this state of the negotiation (W3C `InvalidStateError`), or a local description that is not the last one written. */
        public class WrongState(
            public val error: JsepError,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is WrongState && other.error == error

            override fun hashCode(): Int = error.hashCode()

            override fun toString(): String = "WrongState(error=$error)"
        }

        /** The text of a description is no SDP, or no session can come of it. */
        public class UnusableDescription(
            public val reason: SdpRejectReason,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is UnusableDescription && other.reason == reason

            override fun hashCode(): Int = reason.hashCode()

            override fun toString(): String = "UnusableDescription(reason=$reason)"
        }

        /** The peer takes no message of this size ([RtcPeerConnection.peerMessageLimit]). */
        public class MessageTooLarge(
            public val reason: MessageRefusedReason,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is MessageTooLarge && other.reason == reason

            override fun hashCode(): Int = reason.hashCode()

            override fun toString(): String = "MessageTooLarge(reason=$reason)"
        }

        /** The data channel could not be opened: its id is taken, or there are none left. */
        public class ChannelRefused(
            public val refusal: DataChannelOpenRefusal,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is ChannelRefused && other.refusal == refusal

            override fun hashCode(): Int = refusal.hashCode()

            override fun toString(): String = "ChannelRefused(refusal=$refusal)"
        }

        /** The browser would not do it, for a reason that has no case of its own here. */
        public class RefusedByBrowser(
            public val error: BrowserError,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is RefusedByBrowser && other.error == error

            override fun hashCode(): Int = error.hashCode()

            override fun toString(): String = "RefusedByBrowser(error=$error)"
        }
    }

    /** There is no way to the peer. When [reason] is [PeerConnectionFailureReason.Ice], [RtcPeerConnection.restartIce] may bring one. */
    public class Network(
        public val reason: PeerConnectionFailureReason,
    ) : WebRtcErrorKind {
        override fun equals(other: Any?): Boolean = other is Network && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Network(reason=$reason)"
    }

    /** It comes from the other side. */
    public sealed interface Peer : WebRtcErrorKind {
        /** The peer closed the channel or the connection, in order. */
        public data object ClosedIt : Peer

        /** The peer broke off, or said or did something that no session can go on with. */
        public class Failed(
            public val reason: PeerConnectionFailureReason,
        ) : Peer {
            override fun equals(other: Any?): Boolean = other is Failed && other.reason == reason

            override fun hashCode(): Int = reason.hashCode()

            override fun toString(): String = "Failed(reason=$reason)"
        }
    }

    /** This side closed the channel or the connection. */
    public data object ClosedHere : WebRtcErrorKind

    /** It is this platform or this library that could not go on. */
    public class Internal(
        public val reason: PeerConnectionFailureReason,
    ) : WebRtcErrorKind {
        override fun equals(other: Any?): Boolean = other is Internal && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Internal(reason=$reason)"
    }
}

/** The names of a browser's errors (`DOMException.name`, `RTCError`) a WebRTC call can end with. */
public enum class BrowserError {
    InvalidState,
    InvalidModification,
    InvalidAccess,
    Syntax,
    Type,
    Range,
    Operation,
    NotSupported,
    Network,

    /** One that is not in this list; the message of the exception has its name. */
    Other,
}

internal fun wrongState(error: JsepError) = WebRtcException(WebRtcErrorKind.UsedWrongly.WrongState(error))

internal fun unusable(reason: SdpRejectReason) = WebRtcException(WebRtcErrorKind.UsedWrongly.UnusableDescription(reason))

internal fun ConnectionEnd.kind(): WebRtcErrorKind =
    when (this) {
        ConnectionEnd.ClosedHere -> WebRtcErrorKind.ClosedHere
        ConnectionEnd.ClosedByPeer -> WebRtcErrorKind.Peer.ClosedIt
        is ConnectionEnd.Failed -> reason.kind()
    }

internal fun PeerConnectionFailureReason.kind(): WebRtcErrorKind =
    when (this) {
        is PeerConnectionFailureReason.Ice,
        is PeerConnectionFailureReason.AddressesNotTold,
        PeerConnectionFailureReason.BrowserFailed,
        -> WebRtcErrorKind.Network(this)
        is PeerConnectionFailureReason.Internal -> WebRtcErrorKind.Internal(this)
        is PeerConnectionFailureReason.Dtls ->
            when (reason) {
                DtlsFailureReason.HandshakeTimeout -> WebRtcErrorKind.Network(this)
                DtlsFailureReason.BackendUnavailable, is DtlsFailureReason.Internal -> WebRtcErrorKind.Internal(this)
                DtlsFailureReason.HandshakeFailure,
                DtlsFailureReason.PeerCertificateMissing,
                DtlsFailureReason.FingerprintMismatch,
                DtlsFailureReason.RoleChangeOnRenegotiation,
                DtlsFailureReason.NewAssociationRequested,
                DtlsFailureReason.RecordLayerError,
                DtlsFailureReason.DowngradeDetected,
                -> WebRtcErrorKind.Peer.Failed(this)
            }
        is PeerConnectionFailureReason.Sctp ->
            when (reason) {
                SctpFailureReason.RetransmissionLimitReached, SctpFailureReason.HandshakeTimeout -> WebRtcErrorKind.Network(this)
                SctpFailureReason.AbortReceived,
                SctpFailureReason.PeerRestarted,
                is SctpFailureReason.ProtocolViolation,
                is SctpFailureReason.PeerMessageTooLarge,
                -> WebRtcErrorKind.Peer.Failed(this)
            }
    }

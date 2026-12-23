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
 *         is WebRtcErrorKind.Network -> showThatItIsOffline()
 *         is WebRtcErrorKind.Peer -> log(e)                  // the other side, or its text
 *         is WebRtcErrorKind.Closed -> Unit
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

/**
 * Whose matter a [WebRtcException] is. This is the coarse axis, and this library's own: the socket library has one for all its protocols, and the place
 * where the two meet is a property beside [WebRtcException.kind], so that no `when` over these cases changes.
 */
public sealed interface WebRtcErrorKind {
    /** The application asked for what cannot be had now, or gave what cannot be used. */
    public sealed interface UsedWrongly : WebRtcErrorKind {
        /** Not in this state of the negotiation (W3C `InvalidStateError`), or a local description that is not the last one written. */
        public class WrongState internal constructor(
            public val why: JsepError,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is WrongState && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "UsedWrongly.WrongState(why=$why)"
        }

        /** The peer takes no message of this size ([PeerConnection.peerMessageLimit]). */
        public class MessageTooLarge internal constructor(
            public val why: MessageRefusedReason,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is MessageTooLarge && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "UsedWrongly.MessageTooLarge(why=$why)"
        }

        /** The data channel could not be opened: its id is taken, or there are none left. */
        public class ChannelRefused internal constructor(
            public val why: DataChannelOpenRefusal,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is ChannelRefused && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "UsedWrongly.ChannelRefused(why=$why)"
        }

        /** The browser would not do it, for a reason that has no case of its own here. */
        public class RefusedByBrowser internal constructor(
            public val why: BrowserError,
        ) : UsedWrongly {
            override fun equals(other: Any?): Boolean = other is RefusedByBrowser && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "UsedWrongly.RefusedByBrowser(why=$why)"
        }
    }

    /**
     * There is no way to the peer, or none that carries a session. When [why] is a [PeerConnectionFailureReason.NoPath], the connection may be
     * [PeerConnectionState.Lost] and not over: [PeerConnection.restartIce] may bring it back.
     */
    public class Network internal constructor(
        public val why: PeerConnectionFailureReason,
    ) : WebRtcErrorKind {
        override fun equals(other: Any?): Boolean = other is Network && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Network(why=$why)"
    }

    /** It comes from the other side, or from what the signalling brought of it. The application need not have made a mistake. */
    public sealed interface Peer : WebRtcErrorKind {
        /**
         * What the signalling brought is no description, none that a session can come of, or none for now. Nothing has changed: a session that is
         * up goes on.
         */
        public class UnusableDescription internal constructor(
            public val why: SdpRejectReason,
        ) : Peer {
            override fun equals(other: Any?): Boolean = other is UnusableDescription && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "Peer.UnusableDescription(why=$why)"
        }

        /** What the signalling brought is no candidate. Others may still come. */
        public class UnusableCandidate internal constructor(
            public val why: CandidateRejectReason,
        ) : Peer {
            override fun equals(other: Any?): Boolean = other is UnusableCandidate && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "Peer.UnusableCandidate(why=$why)"
        }

        /** The peer broke off, or said or did something that no session can go on with. */
        public class Failed internal constructor(
            public val why: PeerConnectionFailureReason,
        ) : Peer {
            override fun equals(other: Any?): Boolean = other is Failed && other.why == why

            override fun hashCode(): Int = why.hashCode()

            override fun toString(): String = "Peer.Failed(why=$why)"
        }
    }

    /** The channel or the connection was closed in order, [by] one of the two sides. */
    public class Closed internal constructor(
        public val by: Side,
    ) : WebRtcErrorKind {
        override fun equals(other: Any?): Boolean = other is Closed && other.by == by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Closed(by=$by)"
    }

    /** It is this platform or this library that could not go on. */
    public class Internal internal constructor(
        public val why: PeerConnectionFailureReason,
    ) : WebRtcErrorKind {
        override fun equals(other: Any?): Boolean = other is Internal && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Internal(why=$why)"
    }
}

/** Why a candidate the signalling brought cannot be used. A line that cannot be read is no error: it is a [SessionDiagnostic]. */
public sealed interface CandidateRejectReason {
    /** It names no section of the description: neither an `sdpMid`, nor an `sdpMLineIndex` from 0 on. */
    public data object NoSection : CandidateRejectReason

    /** The browser did not take it, for [error]. */
    public class RefusedByBrowser internal constructor(
        public val error: BrowserError,
    ) : CandidateRejectReason {
        override fun equals(other: Any?): Boolean = other is RefusedByBrowser && other.error == error

        override fun hashCode(): Int = error.hashCode()

        override fun toString(): String = "RefusedByBrowser(error=$error)"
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

/** Of a description of the peer's that this state does not take. */
internal fun JsepError.InvalidTransition.asRejectReason(): SdpRejectReason = SdpRejectReason.OutOfTurn(from, type)

internal fun unusable(why: SdpRejectReason) = WebRtcException(WebRtcErrorKind.Peer.UnusableDescription(why))

internal fun ConnectionEnd.kind(): WebRtcErrorKind =
    when (this) {
        is ConnectionEnd.Closed -> WebRtcErrorKind.Closed(by)
        is ConnectionEnd.Failed -> why.kind()
    }

internal fun PeerConnectionFailureReason.kind(): WebRtcErrorKind =
    when (this) {
        is PeerConnectionFailureReason.Ice,
        is PeerConnectionFailureReason.HostAddressesWithheld,
        PeerConnectionFailureReason.BrowserFailed,
        -> WebRtcErrorKind.Network(this)
        is PeerConnectionFailureReason.Internal -> WebRtcErrorKind.Internal(this)
        is PeerConnectionFailureReason.Dtls ->
            when (why) {
                DtlsFailureReason.HandshakeTimeout -> WebRtcErrorKind.Network(this)
                DtlsFailureReason.BackendUnavailable, is DtlsFailureReason.Internal -> WebRtcErrorKind.Internal(this)
                DtlsFailureReason.HandshakeFailure,
                DtlsFailureReason.PeerCertificateMissing,
                DtlsFailureReason.FingerprintMismatch,
                DtlsFailureReason.RoleChangeOnRenegotiation,
                DtlsFailureReason.NewAssociationRequested,
                DtlsFailureReason.PeerAlert,
                DtlsFailureReason.RecordLayerError,
                DtlsFailureReason.DowngradeDetected,
                -> WebRtcErrorKind.Peer.Failed(this)
            }
        is PeerConnectionFailureReason.Sctp ->
            when (why) {
                SctpFailureReason.RetransmissionLimitReached, SctpFailureReason.HandshakeTimeout, SctpFailureReason.ShutdownTimeout ->
                    WebRtcErrorKind
                        .Network(
                            this,
                        )
                SctpFailureReason.AbortReceived,
                SctpFailureReason.PeerRestarted,
                is SctpFailureReason.ProtocolViolation,
                is SctpFailureReason.PeerMessageTooLarge,
                -> WebRtcErrorKind.Peer.Failed(this)
            }
    }

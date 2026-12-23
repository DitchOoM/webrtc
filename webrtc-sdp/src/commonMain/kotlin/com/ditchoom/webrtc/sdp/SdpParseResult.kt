package com.ditchoom.webrtc.sdp

/**
 * The outcome of [SessionDescription.parse]. Parse failure is a **typed reject**, never a
 * throw-through or a crash (T0 discipline / DESIGN_PRINCIPLES §6): a caller `when`s over this
 * exhaustively with no `else`, and a hostile datagram can only ever produce a [Reject].
 */
@InternalSdpApi
public sealed interface SdpParseResult {
    @InternalSdpApi
    public data class Success(
        public val description: SessionDescription,
    ) : SdpParseResult

    @InternalSdpApi
    public data class Reject(
        public val reason: SdpRejectReason,
    ) : SdpParseResult
}

/**
 * Why a byte sequence is not a well-formed SDP document. A sealed, exhaustive vocabulary — the
 * discriminant is the type, never a string (directive #3); the diagnostic detail rides as data.
 * These map into the `SocketException` hierarchy at the session layer.
 *
 * Only **structural** failures are rejects here (the line grammar of RFC 8866 §5). Semantic
 * interpretation of a specific line — a malformed `o=`, `m=`, or `a=fingerprint` — is deferred to the
 * typed field interpreters ([Origin.parse], [MediaLine.parse], …), which are null-on-malformed, so a
 * document with one broken attribute still parses and round-trips (mirrors STUN's `RawAttribute`).
 */
public sealed interface SdpRejectReason {
    /** The datagram was empty — SDP requires at least a `v=0` line (RFC 8866 §5). */
    public data object Empty : SdpRejectReason

    /** The bytes were not valid UTF-8 text (SDP is a text protocol, RFC 8866 §5). */
    public data object NotText : SdpRejectReason

    /**
     * Well-formed, but no `a=ice-ufrag` and `a=ice-pwd` for the data channel's transport, without which no session can come of it
     * (RFC 9429 §5.8.3). The session layer says this, never the parser.
     */
    public data object MissingIceCredentials : SdpRejectReason

    /**
     * Well-formed, but no `a=fingerprint` for the data channel's transport that a certificate could be checked against: none at all, or only
     * ones of hash functions other than SHA-256, which every WebRTC endpoint must be able to give (RFC 8827 §6.5, RFC 9429 §5.8.3). The
     * session layer says this, never the parser.
     */
    public data object NoUsableFingerprint : SdpRejectReason

    /** An answer whose `a=setup` leaves the DTLS role open: it must be `active` or `passive` (RFC 8842 §5.3). The session layer says this. */
    public class SetupNotAnswered(
        public val setup: SetupRole,
    ) : SdpRejectReason {
        override fun equals(other: Any?): Boolean = other is SetupNotAnswered && other.setup == setup

        override fun hashCode(): Int = setup.hashCode()

        override fun toString(): String = "SetupNotAnswered(setup=$setup)"
    }

    /** The offer restarts ICE, and the answer has the ufrag and the password from before (RFC 9429 §5.10). The session layer says this. */
    public data object IceRestartNotAnswered : SdpRejectReason

    /** An answer with another ufrag or password than before, to an offer that restarts nothing (RFC 9429 §5.10). The session layer says this. */
    public data object IceRestartNotOffered : SdpRejectReason

    /**
     * A description of this [type] is not awaited in this [state]: an answer nobody asked for, or one that comes after its offer was taken back,
     * which an application may just as well ignore. The session layer says this.
     */
    public class OutOfTurn(
        public val state: SignalingState,
        public val type: SdpType,
    ) : SdpRejectReason {
        override fun equals(other: Any?): Boolean = other is OutOfTurn && other.state == state && other.type == type

        override fun hashCode(): Int = state.hashCode() * 31 + type.hashCode()

        override fun toString(): String = "OutOfTurn(state=$state, type=$type)"
    }

    /** A browser does not take it, and says no more than the message of the exception has. The session layer says this. */
    public data object RefusedByBrowser : SdpRejectReason

    /** Signalling named the description's type with a [word] other than `offer`, `answer` and `pranswer`. The session layer says this. */
    public class UnknownDescriptionType(
        public val word: String,
    ) : SdpRejectReason {
        override fun equals(other: Any?): Boolean = other is UnknownDescriptionType && other.word == word

        override fun hashCode(): Int = word.hashCode()

        override fun toString(): String = "UnknownDescriptionType(word=$word)"
    }

    /** A line was not of the form `<type>=<value>` with a single-character type (RFC 8866 §5). */
    public class MalformedLine(
        public val lineIndex: Int,
        public val line: String,
    ) : SdpRejectReason {
        override fun equals(other: Any?): Boolean = other is MalformedLine && other.lineIndex == lineIndex && other.line == line

        override fun hashCode(): Int = listOf(lineIndex, line).hashCode()

        override fun toString(): String = "MalformedLine(lineIndex=$lineIndex, line=$line)"
    }

    /** The first line was not a version line `v=…` (RFC 8866 §5.1: `v=` must come first). */
    public data object MissingVersion : SdpRejectReason

    /** The version was present but not `0`, the only version this codec speaks (RFC 8866 §5.1). */
    public class UnsupportedVersion(
        public val version: String,
    ) : SdpRejectReason {
        override fun equals(other: Any?): Boolean = other is UnsupportedVersion && other.version == version

        override fun hashCode(): Int = version.hashCode()

        override fun toString(): String = "UnsupportedVersion(version=$version)"
    }
}

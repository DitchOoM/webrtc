package com.ditchoom.webrtc.sctp.association

import com.ditchoom.webrtc.sctp.InternalSctpApi
import com.ditchoom.webrtc.sctp.StreamId

/**
 * The lifecycle phase of an [SctpAssociation] (RFC 4960 §4). A **sealed** set so a consumer's `when` is
 * exhaustive with no `else`; the cross-cutting protocol data (TSN counters, send/retransmit queues,
 * congestion state) lives on the association itself — this discriminant is the phase only. The illegal
 * "established AND closed" style combinations a boolean bag would allow are unrepresentable
 * (DESIGN_PRINCIPLES §4).
 */
@InternalSctpApi
public sealed interface SctpAssociationState {
    /** No association — before [SctpEvent.Associate], or after a completed shutdown / abort. */
    @InternalSctpApi
    public data object Closed : SctpAssociationState

    /** Sent INIT, awaiting INIT-ACK (RFC 4960 §4). The active-open side's first wait. */
    @InternalSctpApi
    public data object CookieWait : SctpAssociationState

    /** Sent COOKIE-ECHO, awaiting COOKIE-ACK (RFC 4960 §4). */
    @InternalSctpApi
    public data object CookieEchoed : SctpAssociationState

    /** The four-way handshake completed — user data may flow (RFC 4960 §4). */
    @InternalSctpApi
    public data object Established : SctpAssociationState

    /** A local shutdown was requested; draining outstanding data before SHUTDOWN (RFC 4960 §9.2). */
    @InternalSctpApi
    public data object ShutdownPending : SctpAssociationState

    /** Sent SHUTDOWN, awaiting SHUTDOWN-ACK (RFC 4960 §9.2). */
    @InternalSctpApi
    public data object ShutdownSent : SctpAssociationState

    /** Received the peer's SHUTDOWN; draining our outstanding data before SHUTDOWN-ACK (RFC 4960 §9.2). */
    @InternalSctpApi
    public data object ShutdownReceived : SctpAssociationState

    /** Sent SHUTDOWN-ACK, awaiting SHUTDOWN-COMPLETE (RFC 4960 §9.2). */
    @InternalSctpApi
    public data object ShutdownAckSent : SctpAssociationState
}

/**
 * Why an [SctpAssociation] failed — a sealed, exhaustive vocabulary; the discriminant is the type,
 * never a string (directive #3). These map into the `SocketException` hierarchy at the PeerConnection
 * layer. Diagnostic detail rides as data on the variant.
 */
public sealed interface SctpFailureReason {
    /** The peer sent an ABORT (RFC 4960 §3.3.7). Carries whether the T-bit reflected our tag. */
    public data object AbortReceived : SctpFailureReason

    /** The retransmission error counter crossed Association.Max.Retrans (RFC 4960 §8.1). */
    public data object RetransmissionLimitReached : SctpFailureReason

    /** The peer went on without completing our shutdown for five times RTO.Max (RFC 9260 section 9.2, T5-shutdown-guard). */
    public data object ShutdownTimeout : SctpFailureReason

    /** INIT / COOKIE-ECHO exceeded Max.Init.Retransmits without a response (RFC 4960 §4). */
    public data object HandshakeTimeout : SctpFailureReason

    /**
     * The peer restarted the association (RFC 4960 §5.2.4 action A). The *association* recovered onto
     * the peer's new TCB, but every stream that was open on the old one is gone with it, so the
     * DataChannel layer above tears down — see [SctpOutput.PeerRestarted].
     */
    public data object PeerRestarted : SctpFailureReason

    /**
     * A handshake chunk was malformed or arrived out of the protocol's expected order in a way that
     * cannot be recovered (e.g. an INIT-ACK with no State Cookie, or a cookie we did not mint).
     */
    public class ProtocolViolation(
        public val detail: ProtocolViolationKind,
    ) : SctpFailureReason {
        override fun equals(other: Any?): Boolean = other is ProtocolViolation && other.detail == detail

        override fun hashCode(): Int = detail.hashCode()

        override fun toString(): String = "ProtocolViolation(detail=$detail)"
    }

    /**
     * The peer sent a user message larger than the `a=max-message-size` this endpoint advertised
     * (RFC 8841 §6), so the association was ABORTed with a Protocol Violation cause (RFC 4960 §3.3.7).
     *
     * A variant of its own rather than a [ProtocolViolationKind], because that enum is documented as the
     * *handshake* faults and every one of its cases is fatal before an association exists. This one
     * happens mid-session, on a working association, and carries the three numbers that make it
     * actionable — which stream, what we promised, and what arrived.
     *
     * [observedBytes] is what was **held** when the ceiling was crossed, not the message's final size:
     * the refusal happens as soon as enough of one message has arrived to be certain, and the rest of it
     * never does.
     */
    public class PeerMessageTooLarge(
        public val streamId: StreamId,
        public val ceilingBytes: Long,
        public val observedBytes: Long,
    ) : SctpFailureReason {
        init {
            require(observedBytes > ceilingBytes) {
                "$observedBytes bytes does not exceed the advertised ceiling of $ceilingBytes"
            }
        }

        override fun equals(other: Any?): Boolean =
            other is PeerMessageTooLarge &&
                other.streamId == streamId &&
                other.ceilingBytes == ceilingBytes &&
                other.observedBytes == observedBytes

        override fun hashCode(): Int = listOf(streamId, ceilingBytes, observedBytes).hashCode()

        override fun toString(): String =
            "PeerMessageTooLarge(streamId=$streamId, ceilingBytes=$ceilingBytes, observedBytes=$observedBytes)"
    }
}

/**
 * The specific handshake/protocol fault behind an [SctpFailureReason.ProtocolViolation].
 *
 * A COOKIE-ECHO carrying a cookie this endpoint did not mint is deliberately **not** here: RFC 4960
 * §5.1.5 says to *silently discard* it (it may be a stale, replayed, or forged cookie), so it never
 * escalates to a typed failure — only these two genuinely-fatal handshake faults do.
 */
public enum class ProtocolViolationKind {
    /** An INIT-ACK carried no State Cookie parameter (RFC 4960 §3.3.3.1). */
    MissingStateCookie,

    /** An INIT advertised zero inbound or outbound streams (RFC 4960 §3.3.2 requires ≥ 1). */
    ZeroStreams,
}

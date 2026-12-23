package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.InternalSctpApi
import kotlin.time.Duration

/**
 * An input to the sans-io [SctpAssociation] (ARCHITECTURE §5.1). The driver owns I/O and the clock; it feeds
 * these and applies the returned [SctpOutput]s. Every `handle(event, now)` call carries `now` — the
 * core never reads a clock — so the whole association (handshake, RTO/T3-rtx, delayed SACK, shutdown)
 * runs under `runTest` virtual time on every platform.
 */
@InternalSctpApi
public sealed interface SctpEvent {
    /**
     * Begin the association as the active opener (RFC 4960 §5.1): emit an INIT and enter `CookieWait`.
     * In WebRTC the DTLS client drives this (RFC 8831 §6). Idempotent-guarded: ignored unless closed.
     */
    @InternalSctpApi
    public data object Associate : SctpEvent

    /**
     * An SCTP packet arrived from the transport below (DTLS in production, the plaintext vnet seam in
     * tests). [payload] is a borrowed view valid only for this call — the core copies anything it must
     * retain (reassembly, cookie). Non-SCTP / malformed bytes are dropped as a typed reject internally,
     * never a throw (T0 discipline).
     */
    @InternalSctpApi
    public data class DatagramReceived(
        public val payload: ReadBuffer,
    ) : SctpEvent

    /**
     * The upper layer (a DataChannel / DCEP) wants to send [payload] as one user message, fragmented
     * as needed, per [options]. [payload] is borrowed for this call only; the association copies what it
     * queues. Rejected (no output) unless the association is `Established`.
     */
    @InternalSctpApi
    public data class SendMessage(
        public val options: SctpSendOptions,
        public val payload: ReadBuffer,
    ) : SctpEvent

    /**
     * Reset this endpoint's **outgoing** streams (RFC 6525 §4.1) — which is how RFC 8831 §6.7 closes a
     * data channel: the closing side resets its outgoing stream, the peer sees the incoming reset and
     * resets its own outgoing half, and the channel is closed once both directions have been reset.
     *
     * Queued, not immediate: RFC 6525 §5.1.2 allows only one outstanding request at a time, so a reset
     * asked for while another is in flight is accumulated and sent when that one is answered. The result
     * arrives as an [SctpOutput.OutgoingStreamsReset] — including when the peer cannot do it at all
     * ([StreamResetOutcome.Unsupported]), so a caller waiting on the close is never left without an answer.
     *
     * The upper layer must have stopped sending on these streams before asking: the request names the
     * last TSN assigned at the moment it goes out, and data queued after that is data the peer will
     * deliver on a stream whose SSN state has already been reset out from under it.
     */
    @InternalSctpApi
    public data class ResetStreams(
        public val scope: StreamResetScope,
    ) : SctpEvent

    /**
     * Ask the peer for [count] more **outgoing** streams than the handshake settled (RFC 6525 §4.5) —
     * which the peer grants by increasing its own inbound count.
     *
     * Queued exactly like [ResetStreams], and for the same reason: §5.1.2 allows one outstanding
     * reconfiguration request at a time, and these two share that single slot. Several requests while one
     * is in flight accumulate into one, so a burst of opens waiting on capacity costs one round trip.
     *
     * The result arrives as [SctpOutput.OutgoingStreamsAdded] — including when the request never reaches
     * the wire ([StreamAddOutcome.NotAdded.Unsupported], [StreamAddOutcome.NotAdded.WouldOverflow]) — so a
     * caller waiting on the capacity is never left without an answer. On success the new ceiling is also
     * announced as [SctpOutput.OutgoingCapacityChanged].
     */
    @InternalSctpApi
    public data class RequestMoreOutgoingStreams(
        public val count: StreamCount,
    ) : SctpEvent

    /**
     * The upper layer has finished with a message this association delivered — give its receive-buffer
     * space back (RFC 4960 §3.3.2 a_rwnd).
     *
     * **The other half of [SctpOutput.MessageReceived], and not optional.** A delivered message's bytes stay
     * charged against the window this endpoint advertises until [receipt] comes back, so a driver that
     * delivers and never credits closes its own receive window one message at a time and eventually stalls
     * a peer that is behaving perfectly. That failure is silent and cumulative, which is why the credit is
     * fused with the buffer release wherever a message is *not* delivered onward (`InboundDelivery.discard`)
     * — forgetting the one then means forgetting the other, and the pool census already catches that.
     *
     * Idempotent and unforgeable. Crediting one receipt twice credits once, and a receipt from an
     * association that has since been torn down credits nothing — both are ordinary races between an
     * application coroutine and a teardown, not caller errors. [DeliveryReceipt]'s constructor is internal,
     * so the only receipts in existence are ones this association issued.
     *
     * A credit that reopens a window which was advertising **zero** emits a SACK immediately. Nothing else
     * would: no DATA is arriving to trigger the delayed-SACK path — that is exactly what a shut window
     * stops — so without this the peer learns only when its own RFC 4960 §6.1 probe times out, an RTO of
     * silence for a receiver that is ready now.
     */
    @InternalSctpApi
    public data class MessageConsumed(
        public val receipt: DeliveryReceipt,
    ) : SctpEvent

    /** Begin a graceful shutdown (RFC 4960 §9.2): drain outstanding data, then SHUTDOWN handshake. */
    @InternalSctpApi
    public data object Shutdown : SctpEvent

    /** Abort the association immediately (RFC 4960 §9.1): emit ABORT and close. */
    @InternalSctpApi
    public data object Abort : SctpEvent

    /**
     * The layer below moved, or named itself for the first time — RFC 8261 §6.1: *"If the SCTP layer is
     * notified about a path change by its lower layers, SCTP SHOULD retest the path MTU and reset the
     * congestion state to the initial state."* **Nothing could say this before**, which is the gap this
     * event closes: after an RFC 8445 §9 ICE restart moved the 5-tuple, the association carried the
     * retired path's cwnd, ssthresh and SRTT, a T3 armed from a backed-off RTO, and a
     * consecutive-error budget that a migration performed *because* the old path was failing had already
     * half spent.
     *
     * **One event, not two.** "The path was assessed for the first time" and "the path migrated" are the
     * same notification with different histories, and the association is the only party that knows which
     * it is — it holds the previous [SctpPathProfile]. Splitting them would have made every driver
     * responsible for a distinction it has to re-derive, and a driver that got it wrong would reset a
     * healthy path's congestion state on the first packet of every session.
     *
     * [SctpPathProfile.Assessed.identity] is the whole discriminant. An identity equal to the current one
     * is a re-statement — the profile is adopted and nothing is discarded — which is what lets a session
     * layer republish on every ICE event without having to filter first.
     *
     * Delivering this is **optional**: an association that never receives one stays
     * [SctpPathProfile.Unassessed] and behaves exactly as it did before the event existed.
     */
    @InternalSctpApi
    public data class PathChanged(
        public val path: SctpPathProfile.Assessed,
    ) : SctpEvent

    /**
     * Something below has asked the peer over this path and got its answer after [roundTrip]. When the retransmission timer has run out since the
     * peer last acknowledged anything, the path was silent and is back, so the oldest chunk goes at once instead of at the end of a time that has
     * doubled again and again.
     */
    @InternalSctpApi
    public data class PathAnswered(
        public val roundTrip: Duration,
    ) : SctpEvent

    /**
     * The layer below says the most one SCTP packet can be right now (what it takes in a datagram, DTLS record overhead already
     * taken off). Fragments are cut to fit it. When it drops, the DATA chunks that went out too big are sent again as new
     * messages and the ones not yet sent are cut again (see [SctpAssociation]); when it is [SctpPacketLimit.Unknown] the
     * association keeps what it had. A driver sends it whenever its reading changes, and may send it every turn.
     */
    @InternalSctpApi
    public data class PacketLimit(
        public val limit: SctpPacketLimit,
    ) : SctpEvent

    /** The driver's timer reached [SctpAssociation.nextDeadline] — run every retransmit/SACK/timer due now. */
    @InternalSctpApi
    public data object TimerFired : SctpEvent
}

/** What the layer below takes in one datagram for an SCTP packet. */
@InternalSctpApi
public sealed interface SctpPacketLimit {
    /** The layer below does not know or does not say. */
    @InternalSctpApi
    public data object Unknown : SctpPacketLimit

    /** A packet of up to [bytes] goes through (common header and chunks together). */
    @InternalSctpApi
    public data class Bytes(
        public val bytes: Int,
    ) : SctpPacketLimit {
        init {
            require(bytes >= 1) { "a packet limit of $bytes bytes carries nothing" }
        }
    }
}

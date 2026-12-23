package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.StreamAddOutcome
import com.ditchoom.webrtc.sctp.association.StreamCount

/**
 * Why a data channel could not be opened. Every variant is a fact about the **stream-id space**, which is
 * the one resource an open can run out of: RFC 8832 §6 gives each side half of a 16-bit space, an id is
 * reusable only after both directions of its close have been reset (RFC 8831 §6.7), and RFC 4960 §5.1.1
 * caps how much of that space the association negotiated.
 *
 * Typed, and told as [ChannelEnding.Refused], because the alternative is what this replaces:
 * `StreamId(nextStreamId)` threw `IllegalArgumentException` from inside the serialized drive loop the
 * moment the cursor stepped past the id space. On Kotlin/Native an uncaught throw in a launched coroutine
 * is process death rather than something a consumer can catch, and the `open()` deferred that was waiting
 * on it never completed either way — so the failure mode of running out of stream ids was "the application
 * disappears" on one target and "the call hangs forever" on the rest.
 *
 * [description] is a diagnostic. The variant is the discriminant (directive #3).
 */
public sealed interface DataChannelOpenRefusal {
    /** Human-readable detail for a log or an exception message — never matched on. */
    public val description: String

    /**
     * [id] is a legal stream identifier but sits at or above the [capacity] this association negotiated,
     * so the peer would answer data on it with an Invalid Stream Identifier ERROR (RFC 4960 §3.3.10.1).
     */
    public class StreamIdOutsideNegotiatedRange(
        public val id: StreamId,
        public val capacity: StreamCount,
    ) : DataChannelOpenRefusal {
        override val description: String
            get() = "stream id ${id.value} is outside the ${capacity.value} streams this association negotiated"

        override fun equals(other: Any?): Boolean = other is StreamIdOutsideNegotiatedRange && other.id == id && other.capacity == capacity

        override fun hashCode(): Int = listOf(id, capacity).hashCode()

        override fun toString(): String = "StreamIdOutsideNegotiatedRange(id=$id, capacity=$capacity)"
    }

    /** [id] already backs an open data channel. */
    public class StreamIdInUse(
        public val id: StreamId,
    ) : DataChannelOpenRefusal {
        override val description: String get() = "stream id ${id.value} already backs an open data channel"

        override fun equals(other: Any?): Boolean = other is StreamIdInUse && other.id == id

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "StreamIdInUse(id=$id)"
    }

    /**
     * [id]'s channel is closing: one direction of its RFC 6525 reset has landed and the other has not.
     * Reusing it now would hand a new channel the Stream Sequence Number state of the old one.
     */
    public class StreamIdClosing(
        public val id: StreamId,
    ) : DataChannelOpenRefusal {
        override val description: String get() = "stream id ${id.value} is mid-close and its state is not yet reset on both sides"

        override fun equals(other: Any?): Boolean = other is StreamIdClosing && other.id == id

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "StreamIdClosing(id=$id)"
    }

    /**
     * [id] is spent for the life of the association: the peer refused to reset it, or cannot reset streams
     * at all, so it still holds Stream Sequence Number state we can never clear (RFC 6525 §5.1).
     */
    public class StreamIdBurned(
        public val id: StreamId,
    ) : DataChannelOpenRefusal {
        override val description: String get() = "stream id ${id.value} was never reset by the peer and is spent for this association"

        override fun equals(other: Any?): Boolean = other is StreamIdBurned && other.id == id

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "StreamIdBurned(id=$id)"
    }

    /**
     * Every id of this endpoint's parity has been handed out and none has come back — the 16-bit space
     * itself is gone, not merely the negotiated part of it, so no amount of RFC 6525 §4.5 growth helps.
     */
    public data object StreamIdSpaceExhausted : DataChannelOpenRefusal {
        override val description: String get() = "every stream id of this endpoint's parity is spent"
    }

    /**
     * The association ran out of negotiated streams, `StreamGrowthPolicy.AddStreams` asked the peer for
     * more (RFC 6525 §4.5), and [refusal] is what came back. Distinct from
     * [StreamIdOutsideNegotiatedRange], which is the same shortage under `StreamGrowthPolicy.Fixed` where
     * nothing was ever asked: one says "we did not ask", the other says "we asked and this is the answer".
     */
    public class PeerWouldNotAddStreams(
        public val refusal: StreamAddOutcome.NotAdded,
    ) : DataChannelOpenRefusal {
        override val description: String get() = "the peer did not add outgoing streams: $refusal"

        override fun equals(other: Any?): Boolean = other is PeerWouldNotAddStreams && other.refusal == refusal

        override fun hashCode(): Int = refusal.hashCode()

        override fun toString(): String = "PeerWouldNotAddStreams(refusal=$refusal)"
    }
}

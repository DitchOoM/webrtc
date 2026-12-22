package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.BufferedAmount
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelOpenRefusal
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * One data channel (W3C `RTCDataChannel`): messages in both directions, by default all of them and in order. It is the same object before
 * the connection is up, while it is and after its end, whichever side opened it and on every platform.
 *
 * ```
 * val chat = pc.createDataChannel(DataChannelConfig(label = "chat"))
 * chat.send("hello")                                   // waits until the peer is there
 * chat.receive().collect { message -> … ; message.release() }
 * ```
 */
@SubclassOptInRequired(ExternalRtcPeerConnectionImplementation::class)
public interface DataChannel {
    /** Its label, protocol, order, reliability and how its id is agreed on. For a channel of the peer's, as the peer opened it. */
    public val config: DataChannelConfig

    /** W3C `readyState`, with the channel's id while it has one and the reason of its end. */
    public val state: StateFlow<DataChannelState>

    /** How much of what was sent has not left yet (W3C `bufferedAmount`). Nothing for a channel that is over. */
    public val bufferedAmount: StateFlow<BufferedAmount>

    /**
     * Returns when no more than [threshold] is buffered: W3C's `bufferedAmountLowThreshold` and its event, as a wait. [send] waits for room
     * by itself; this is for a sender that has to decide what to send at the last moment.
     *
     * @throws WebRtcException when the connection has ended or failed with more than that still to go. A channel closed in order still sends
     *   what it has taken.
     */
    public suspend fun awaitBufferedAmountLow(threshold: BufferedAmount = BufferedAmount.ZERO)

    /**
     * Sends one message. Returns when this side has taken it, and then it is delivered unless the connection fails or [config] allows less:
     * [close] and [RtcPeerConnection.close] still send it. Waits while the channel is not open yet and while too much is buffered, so a plain
     * loop of sends goes at the peer's pace.
     *
     * Whatever it throws, a cancellation included, the message was not sent and can be sent again without arriving twice. So under
     * `withTimeout` a send that ran into the limit was not sent.
     *
     * The payload stays the caller's, who may use its memory again when this has ended.
     *
     * @throws WebRtcException when the channel or its connection is over, when the peer takes no message of this size, and while the connection
     *   has failed: when [RtcPeerConnection.restartIce] has brought it back, the channel sends again.
     */
    public suspend fun send(message: DataChannelPayload)

    /** [send] of a text message. */
    public suspend fun send(text: CharSequence): Unit = send(DataChannelPayload.Text(text))

    /** [send] of a binary message: what is between the position of [bytes] and its limit. */
    public suspend fun send(bytes: ReadBuffer): Unit = send(DataChannelPayload.Binary(bytes))

    /**
     * The messages, each to one collector; collecting again goes on where the last one stopped. A message is the collector's to
     * [release][DataChannelPayload.release]. The peer is asked for more as the messages are taken, so a slow collector slows it down.
     *
     * It completes only when the **channel** was closed, by either side, and then everything the peer had sent before it closed has come. Any
     * other end throws, after the messages that arrived: a file that was cut off never looks complete. That includes a connection that was
     * closed with the channel open, here or by the peer, so a sender closes the channel when it has sent everything.
     *
     * @throws WebRtcException when the connection ended under the channel, or the channel could not be opened. While the connection has only
     *   failed and [RtcPeerConnection.restartIce] can bring it back, this waits.
     */
    public fun receive(): Flow<DataChannelPayload>

    /** Closes this channel and leaves the connection as it is. What was sent before still arrives, and then the peer's [receive] completes. */
    public suspend fun close()
}

/** Where a [DataChannel] stands. */
public sealed interface DataChannelState {
    /** The connection is not up yet. [DataChannel.send] waits. */
    public data object Connecting : DataChannelState

    /** It carries messages, under the [id] the peer knows it by as well. */
    public class Open(
        public val id: StreamId,
    ) : DataChannelState {
        override fun equals(other: Any?): Boolean = other is Open && other.id == id

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "Open(id=$id)"
    }

    /** It is over, for good. */
    public class Closed(
        public val end: DataChannelEnd,
    ) : DataChannelState {
        override fun equals(other: Any?): Boolean = other is Closed && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Closed(end=$end)"
    }
}

/** How a [DataChannel] ended. */
public sealed interface DataChannelEnd {
    /** [DataChannel.close]. */
    public data object ClosedHere : DataChannelEnd

    /** The peer closed the channel, after everything it had sent on it arrived. */
    public data object ClosedByPeer : DataChannelEnd

    /** It could not be opened. */
    public class Refused(
        public val refusal: DataChannelOpenRefusal,
    ) : DataChannelEnd {
        override fun equals(other: Any?): Boolean = other is Refused && other.refusal == refusal

        override fun hashCode(): Int = refusal.hashCode()

        override fun toString(): String = "Refused(refusal=$refusal)"
    }

    /** Nobody closed it: the connection ended under it, which may have been in the middle of something. */
    public class ConnectionOver(
        public val end: ConnectionEnd,
    ) : DataChannelEnd {
        override fun equals(other: Any?): Boolean = other is ConnectionOver && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "ConnectionOver(end=$end)"
    }
}

internal fun DataChannelEnd.kind(): WebRtcErrorKind =
    when (this) {
        DataChannelEnd.ClosedHere -> WebRtcErrorKind.ClosedHere
        DataChannelEnd.ClosedByPeer -> WebRtcErrorKind.Peer.ClosedIt
        is DataChannelEnd.Refused -> WebRtcErrorKind.UsedWrongly.ChannelRefused(refusal)
        is DataChannelEnd.ConnectionOver -> end.kind()
    }

/** What [DataChannel.receive] ends with, after the last message. */
internal fun DataChannelEnd.finishReceiving() =
    when (this) {
        DataChannelEnd.ClosedHere, DataChannelEnd.ClosedByPeer -> Unit
        is DataChannelEnd.Refused, is DataChannelEnd.ConnectionOver -> throw WebRtcException(kind())
    }

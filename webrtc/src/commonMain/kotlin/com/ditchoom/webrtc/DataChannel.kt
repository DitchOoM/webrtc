package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.BufferedAmount
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelOpenRefusal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * One data channel (W3C `RTCDataChannel`): messages in both directions, by default all of them and in order. It is the same object before
 * the connection is up, while it is and after its end, whichever side opened it and on every platform.
 *
 * ```
 * val chat = pc.createDataChannel("chat")
 * chat.send("hello")                                   // waits until the peer is there
 * val end = chat.receiveEach { message ->              // until the channel is over
 *     if (message is ReceivedMessage.Text) show(message.text)
 * }
 * ```
 */
@MustUseReturnValues
@SubclassOptInRequired(ExternalPeerConnectionImplementation::class)
public interface DataChannel {
    /** Its label, protocol, order, reliability and how its id is agreed on. For a channel of the peer's, as the peer opened it. */
    public val config: DataChannelConfig

    /** W3C `readyState`, with the channel's id while it has one and the reason of its end. */
    public val state: StateFlow<DataChannelState>

    /** How much of what was sent has not left yet (W3C `bufferedAmount`), also while it is closing. Nothing for a channel that is over. */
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
     * Sends one text message. Returns when this side has taken it, and then it is delivered unless the connection fails or [config] allows
     * less: [close] and [PeerConnection.close] still send it. Waits while the channel is not open yet and while too much is buffered, so a
     * plain loop of sends goes at the peer's pace.
     *
     * Whatever it throws, a cancellation included, the message was not sent and can be sent again without arriving twice. So under
     * `withTimeout` a send that ran into the limit was not sent.
     *
     * A path can be [lost][PeerConnectionState.Lost] and come back, for example when a phone was asleep for more than half a minute. A send that is
     * waiting at that moment throws, and so does each one until the path is back. The channel stays open, so wait for
     * [PeerConnectionState.Connected] and send the same message again; a loop of sends that ends with the first exception stays ended.
     *
     * @throws WebRtcException when the channel or its connection is over, when the peer takes no message of this size, and while the connection
     *   is [PeerConnectionState.Lost].
     */
    public suspend fun send(text: CharSequence)

    /**
     * Sends one binary message, what is between the position of [bytes] and its limit, in the same way. The memory stays the caller's, who may
     * use it again when this has ended.
     */
    public suspend fun send(bytes: ReadBuffer)

    /**
     * Hands [handle] every message, one after the other and in their order, until the channel is over, and says how it ended. It does not throw
     * for any end, so nothing happens to the coroutine it runs in when the other side leaves; but the answer is worth a look:
     *
     * ```
     * val end = file.receiveEach { message -> if (message is ReceivedMessage.Binary) out.write(message.bytes) }
     * when (end) {
     *     ChannelEnd.Closed(Side.Peer) -> out.complete()         // the only end after which nothing that was sent is missing
     *     else -> out.discard()
     * }
     * ```
     *
     * A message is lent for the length of the block; [ReceivedMessage.Binary.copy] keeps one. The peer is asked for more as the blocks end, so a
     * slow one slows it down. A block that throws, or a caller that is cancelled, stops receiving; calling this again goes on with the next
     * message, which may have come while the caller was being cancelled. Two at a time share the messages out.
     *
     * [ChannelEnd.Closed] by [Side.Peer] says that every message was handed over, to this call or another one. After a [close] of this side, of the
     * channel or of the connection, that gave messages back unread, the answer is by [Side.Here], also when the peer had ended the channel or the
     * connection before, or that had failed. Once it is told, every later call answers the same.
     *
     * While the connection is [PeerConnectionState.Lost], this waits.
     *
     * In a browser nothing slows the peer down: messages that wait for their block are kept, however many there are.
     */
    public suspend fun receiveEach(handle: suspend (ReceivedMessage) -> Unit): ChannelEnd

    /**
     * Closes this channel and leaves the connection as it is. It returns at once. What was sent before still arrives, and then the peer's
     * [receiveEach] ends. No block of our own [receiveEach] begins any more: messages it has not been given, and those still on their way, are
     * lost. That holds for a channel the peer has closed as well.
     *
     * The state is [DataChannelState.Closing] until the peer has everything. To know that a file has arrived, close the channel and wait:
     *
     * ```
     * file.close()
     * val arrived = file.awaitClosed() == ChannelEnd.Closed(Side.Here)
     * ```
     *
     * It says that the bytes are with the peer, not that its application has read them. In a browser it is the browser's word, which it gives for
     * the same reason.
     */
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

    /**
     * This side has closed it, and what it had sent before is still on its way: [DataChannel.bufferedAmount] goes on telling how much has not
     * left. It becomes [Closed] by [Side.Here] when the peer has everything.
     */
    public data object Closing : DataChannelState

    /**
     * It is over, for good, as [end] says. [ChannelEnd.Closed] by [Side.Here] is a receipt: the peer's side of the connection has said that
     * everything sent on the channel has arrived there. No other end says that.
     */
    public class Closed(
        public val end: ChannelEnd,
    ) : DataChannelState {
        override fun equals(other: Any?): Boolean = other is Closed && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Closed(end=$end)"
    }
}

/**
 * Hands [read] the next message and returns what it made of it, or how the channel ended when none comes. The messages after it stay for the next
 * call, and for [DataChannel.receiveEach].
 *
 * ```
 * when (val hello = channel.receiveOne { (it as? ReceivedMessage.Text)?.text }) {
 *     is ReceivedOne.Message -> greet(hello.value)
 *     is ReceivedOne.Ended -> giveUp(hello.end)
 * }
 * ```
 */
public suspend fun <R> DataChannel.receiveOne(read: suspend (ReceivedMessage) -> R): ReceivedOne<R> {
    val enough = Enough()
    var received: ReceivedOne<R>? = null
    return try {
        val end =
            receiveEach { message ->
                received = ReceivedOne.Message(read(message))
                throw enough
            }
        ReceivedOne.Ended(end)
    } catch (stop: Enough) {
        received?.takeIf { stop === enough } ?: throw stop
    }
}

/** What [receiveOne] came back with. */
public sealed interface ReceivedOne<out R> {
    /** What was made of the message. */
    public class Message<out R>(
        public val value: R,
    ) : ReceivedOne<R> {
        override fun equals(other: Any?): Boolean = other is Message<*> && other.value == value

        override fun hashCode(): Int = value.hashCode()

        override fun toString(): String = "Message(value=$value)"
    }

    /** No message came: the channel is over, as [end] says. */
    public class Ended(
        public val end: ChannelEnd,
    ) : ReceivedOne<Nothing> {
        override fun equals(other: Any?): Boolean = other is Ended && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "Ended(end=$end)"
    }
}

/** Ends a [DataChannel.receiveEach] after one message. As a cancellation it is no error of anybody's. */
private class Enough : CancellationException("one message was enough")

/** Waits until the channel is over, and says how it ended. */
public suspend fun DataChannel.awaitClosed(): ChannelEnd = (state.first { it is DataChannelState.Closed } as DataChannelState.Closed).end

/** How a [DataChannel] ended. */
public sealed interface ChannelEnd {
    /**
     * The channel was closed, [by] one of the two sides. When it was the peer, everything it had sent before that has arrived. Whether that was
     * everything it meant to send, only the application's own protocol can say: one that sends the length first knows.
     */
    public class Closed(
        public val by: Side,
    ) : ChannelEnd {
        override fun equals(other: Any?): Boolean = other is Closed && other.by == by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Closed(by=$by)"
    }

    /** Nobody closed the channel: the connection was closed under it, which may have been in the middle of something. */
    public class ConnectionEnded(
        public val by: Side,
    ) : ChannelEnd {
        override fun equals(other: Any?): Boolean = other is ConnectionEnded && other.by == by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "ConnectionEnded(by=$by)"
    }

    /** The connection failed for good, for [why]. */
    public class Failed(
        public val why: PeerConnectionFailureReason,
    ) : ChannelEnd {
        override fun equals(other: Any?): Boolean = other is Failed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failed(why=$why)"
    }

    /** It never opened, for [why]: its id is taken, or there are none left. */
    public class Refused(
        public val why: DataChannelOpenRefusal,
    ) : ChannelEnd {
        override fun equals(other: Any?): Boolean = other is Refused && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Refused(why=$why)"
    }
}

internal fun ChannelEnd.kind(): WebRtcErrorKind =
    when (this) {
        is ChannelEnd.Closed -> WebRtcErrorKind.Closed(by)
        is ChannelEnd.ConnectionEnded -> WebRtcErrorKind.Closed(by)
        is ChannelEnd.Failed -> why.kind()
        is ChannelEnd.Refused -> WebRtcErrorKind.UsedWrongly.ChannelRefused(why)
    }

/** What the end of its connection is for a channel that was open, or was to be. */
internal fun ConnectionEnd.forItsChannels(): ChannelEnd =
    when (this) {
        is ConnectionEnd.Closed -> ChannelEnd.ConnectionEnded(by)
        is ConnectionEnd.Failed -> ChannelEnd.Failed(why)
    }

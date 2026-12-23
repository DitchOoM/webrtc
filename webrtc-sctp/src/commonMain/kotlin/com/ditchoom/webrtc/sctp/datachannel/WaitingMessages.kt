package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.webrtc.sctp.InternalSctpApi
import kotlinx.coroutines.channels.Channel

/**
 * The messages sent on a channel before it is open. The loop takes them in the turn in which the channel gets its stream, so they go out in the
 * same packet as its beginning. After that, and after the end of a channel that never had a stream, a message does not wait here.
 */
@InternalSctpApi
public class WaitingMessages {
    @InternalSctpApi
    public enum class Outcome { Sent, TooLate }

    private val queue = Channel<WaitingMessage>(Channel.UNLIMITED)

    /**
     * Sends [message] as [DataChannelConnection.send] does, or answers that it is [Outcome.TooLate] for that: then nothing was sent, and the
     * channel has a stream or is over. [untilOpen] returns when one of the two is so; when it throws, the message was not sent.
     */
    public suspend fun send(
        message: DataChannelPayload,
        factory: BufferFactory,
        untilOpen: suspend () -> Unit,
    ): Outcome {
        val outgoing = OutgoingMessage.of(message, factory)
        try {
            val waiting = WaitingMessage(outgoing)
            if (queue.trySend(waiting).isFailure) return Outcome.TooLate
            try {
                untilOpen()
            } catch (
                @Suppress("TooGenericExceptionCaught") left: Throwable,
            ) {
                if (waiting.answer.claim.withdraw()) throw left
            }
            return if (waiting.answer.await()) Outcome.Sent else Outcome.TooLate
        } finally {
            outgoing.release()
        }
    }

    /** On the loop: the channel has its stream, and [give] gets every message in order. */
    internal fun handOver(give: (WaitingMessage) -> Unit) {
        queue.close()
        while (true) give(queue.tryReceive().getOrNull() ?: return)
    }

    /** The channel is over and never had a stream. */
    public fun end() {
        handOver { it.answer.notTaken() }
    }
}

internal class WaitingMessage(
    private val message: OutgoingMessage,
) {
    val answer = SendAnswer()

    fun on(channel: DataChannelConnection): SendCommand =
        SendCommand(channel, channel.options(message.ppid), message.payload, message.wireByteCount, answer)
}

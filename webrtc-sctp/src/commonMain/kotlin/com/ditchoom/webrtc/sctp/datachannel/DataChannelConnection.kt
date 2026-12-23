@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.InternalSctpApi
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One open data channel (RFC 8831). [send] posts one user message to the association on this channel's stream with the channel's ordering and
 * reliability; [receiveEach] hands over what arrives. [streamId] is the SCTP stream identifier (RFC 8832 §6).
 *
 * **Backpressure is the suspension.** [send] returns as soon as the association accepts the message
 * while its send buffer is shallow, but once queued-but-unsent bytes pass
 * [SctpConfig.sendBufferHighWaterBytes] it suspends the caller until the peer has acknowledged enough
 * to drain back to [SctpConfig.sendBufferLowWaterBytes]. So the obvious producer loop —
 * `for (chunk in source) channel.send(chunk)` — is already flow-controlled, and a sender that outruns
 * the wire is throttled rather than buffered without bound.
 *
 * [send] says what became of the message. It returns when the association has it, which then sees to its delivery, also through an orderly
 * shutdown. Whatever it throws, a cancellation included, the message was not sent: [SctpClosedException] when this channel or the
 * association is over or shutting down, [MessageRefusedException] when the peer would not take it.
 */
@InternalSctpApi
public class DataChannelConnection internal constructor(
    public val streamId: StreamId,
    public val config: DataChannelConfig,
    private val machine: MachineDoor,
    internal val listener: ChannelListener,
) {
    private sealed interface Life {
        data object Open : Life

        /** We have closed it, and the peer has not said yet that everything has arrived. */
        data object Closing : Life

        class Over(
            val ending: ChannelEnding,
        ) : Life
    }

    private val unread = UnreadMessages<InboundDelivery> { it.discard(machine) }
    private val life = AtomicReference<Life>(Life.Open)

    // Republished by the drive loop, which is the only place that may read the association: a projection of its queue and never a counter this
    // class keeps, so the two cannot disagree.
    internal fun publishBufferedAmount(bytes: Long) {
        listener.bufferedAmount.value = BufferedAmount(bytes)
    }

    /** On the loop, when it has dropped this channel. */
    internal fun nothingBuffered() {
        listener.bufferedAmount.value = BufferedAmount.ZERO
    }

    /** For a channel that is over. */
    internal fun closedException(): SctpClosedException =
        SctpClosedException(
            when (val l = life.load()) {
                Life.Open -> ChannelEnding.AssociationOver(AssociationEnd.InOrder)
                Life.Closing -> ChannelEnding.ClosedHere
                is Life.Over -> l.ending
            },
        )

    internal fun options(
        ppid: PayloadProtocolId,
        on: StreamId = streamId,
    ): SctpSendOptions = SctpSendOptions(on, ppid, delivery = config.delivery, reliability = config.reliability)

    public suspend fun send(message: DataChannelPayload) {
        if (life.load() != Life.Open) throw closedException()
        machine.send(this, message)
    }

    /**
     * Hands [block] every message in order until the channel is over, and says how the reading ended. **[block] owns the message from its first
     * instruction on** and owes it a [DataChannelPayload.release]: it is a reassembly copy allocated from `SctpConfig.bufferFactory`. A caller that
     * is cancelled takes no further message, and calling this again goes on with the next one, also with one that came while it was cancelled.
     *
     * The end of the channel does not end the reading: what had arrived is still handed over. After [abandon], and after our own [close], nothing
     * is, and what was unread is given back.
     *
     * **This is where receive-side flow control closes its loop.** The association's receive window keeps a message's bytes charged until the upper
     * layer is finished with it (RFC 4960 §3.3.2), which it is when [block] ends, however it does. So a reader that takes its time paces the peer
     * through the a_rwnd on every SACK, the only backpressure signal that reaches the far end at all.
     */
    public suspend fun receiveEach(block: suspend (DataChannelPayload) -> Unit): UnreadMessages.End {
        try {
            return unread.eachInline { delivery ->
                try {
                    block(delivery.payload)
                } finally {
                    delivery.consumed(machine)
                    tellWhenNothingIsUnread()
                }
            }
        } finally {
            tellWhenNothingIsUnread()
        }
    }

    /**
     * Close this data channel: stop delivering inbound messages, and reset the outgoing SCTP stream so
     * the peer's channel closes too (RFC 8831 §6.7 / RFC 6525). Returns as soon as the close is posted —
     * the reset itself is an exchange on the wire. The peer answers it when it has everything that was sent before (RFC 6525 §5.2.2), and then
     * the listener hears [ChannelEnding.ClosedHere]; the stream id becomes reusable only once the peer has reset its half in return.
     * Idempotent: a second call posts nothing.
     */
    public fun close() {
        abandon(UnreadMessages.End.GivenBack.Channel) // also when the peer has ended it
        if (life.compareAndSet(Life.Open, Life.Closing)) machine.closeChannel(streamId)
    }

    /**
     * Nobody reads this channel any more, because the application has closed [what]: what is unread is given back, and so is what still arrives. From
     * any thread, also when it is over.
     */
    public fun abandon(what: UnreadMessages.End.GivenBack) {
        unread.abandon(what)
        tellWhenNothingIsUnread()
    }

    private fun tellWhenNothingIsUnread() {
        if (unread.isOver) listener.onNothingUnread()
    }

    internal fun deliver(delivery: InboundDelivery) = unread.add(delivery)

    /** On the loop. The first end stands. */
    internal fun end(ending: ChannelEnding) {
        while (true) {
            val before = life.load()
            val end =
                when (before) {
                    is Life.Over -> return
                    Life.Open -> ending
                    // An association that shut down in order had everything acknowledged first, which is what we were waiting for.
                    Life.Closing ->
                        if (ending is ChannelEnding.AssociationOver &&
                            ending.end == AssociationEnd.InOrder
                        ) {
                            ChannelEnding.ClosedHere
                        } else {
                            ending
                        }
                }
            if (life.compareAndSet(before, Life.Over(end))) {
                nothingBuffered()
                listener.onClosed(end) // before the messages end: whoever sees them end finds out why
                unread.noMore()
                tellWhenNothingIsUnread()
                return
            }
        }
    }
}

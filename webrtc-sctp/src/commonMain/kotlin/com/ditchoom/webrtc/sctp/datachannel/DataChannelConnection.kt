@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.InternalSctpApi
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One open data channel (RFC 8831). [send] posts one user message to the association on this channel's stream with the channel's ordering and
 * reliability; [receive] is the inbound message flow. [streamId] is the SCTP stream identifier (RFC 8832 §6).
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
    private val stack: DataChannelMachine,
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

    private val inbound = Channel<InboundDelivery>(Channel.UNLIMITED)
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
        stack.sendMessage(this, message)
    }

    /**
     * The inbound message flow. **Each buffer is transferred to the collector**, which owes it a
     * `freeIfNeeded()` once it has finished reading — it is a reassembly copy allocated from
     * `SctpConfig.bufferFactory`, and on a pooled or native-memory factory a collector that only reads it
     * keeps that memory out of circulation for the life of the process.
     *
     * Deliberately not drained on close: a closed channel's flow still emits what is already buffered in
     * it, so releasing those here would be taking messages the application can still legitimately read.
     * The corollary is that abandoning a channel with unread messages abandons their buffers too. After our own [close] nothing more is emitted,
     * and what was unread is given back.
     *
     * **This is where receive-side flow control closes its loop.** The association's receive window keeps
     * a message's bytes charged until the upper layer is finished with it (RFC 4960 §3.3.2), and "finished"
     * is defined here as *the collector has had it* — the credit is posted after `emit`, never before. A
     * collector that takes its time therefore paces the peer through the a_rwnd on every SACK, which is the
     * only backpressure signal that reaches the far end at all; the `send()` suspension throttles the local
     * application and says nothing to the peer.
     *
     * The credit is in a `finally` because the terminal operators that end a flow do so **through** `emit`:
     * `first()` takes its value and then aborts the collection from inside the emit that delivered it, and
     * `take(n)` does the same on the nth. Crediting only on a normal return would therefore skip the credit
     * for exactly the two most common ways to read one message — the collector holds the payload, and the
     * window silently keeps the space. Posting it on the way out covers both, and posting it on a genuine
     * cancellation is harmless: at that point the flow is over, and whatever is still queued behind it is
     * dropped with the channel.
     */
    public fun receive(): Flow<DataChannelPayload> =
        flow {
            for (delivery in inbound) {
                if (reading.load() == Reading.Over) {
                    delivery.discard(stack)
                    continue
                }
                try {
                    emit(delivery.payload)
                } finally {
                    delivery.consumed(stack)
                }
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
        if (!life.compareAndSet(Life.Open, Life.Closing)) return
        reading.store(Reading.Over)
        inbound.close()
        while (true) (inbound.tryReceive().getOrNull() ?: break).discard(stack)
        stack.closeChannel(streamId)
    }

    private enum class Reading { Welcome, Over }

    private val reading = AtomicReference(Reading.Welcome)

    internal fun deliver(delivery: InboundDelivery) {
        if (inbound.trySend(delivery).isFailure) delivery.discard(stack)
    }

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
                inbound.close()
                return
            }
        }
    }
}

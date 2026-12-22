package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.BufferedAmount
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedReason
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

/** The [DataChannel] of a [BrowserPeerConnection]. */
@OptIn(ExternalRtcPeerConnectionImplementation::class)
internal class BrowserDataChannel(
    override val config: DataChannelConfig,
    private val channel: BrowserChannel,
    private val owner: BrowserPeerConnection,
) : DataChannel {
    private val inbound = Channel<DataChannelPayload>(Channel.UNLIMITED)

    private val _state = MutableStateFlow<DataChannelState>(DataChannelState.Connecting)
    override val state: StateFlow<DataChannelState> get() = _state

    private val _bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)
    override val bufferedAmount: StateFlow<BufferedAmount> get() = _bufferedAmount

    init {
        channel.tellWhenBufferedAmountIs(0.0)
        channel.listen(
            object : BrowserChannelEvents {
                override fun onOpen() = opened()

                override fun onMessage(message: DataChannelPayload) {
                    if (inbound.trySend(message).isFailure) message.release()
                }

                override fun onBufferedAmountLow() = readBufferedAmount()

                override fun onClose() = closed(owner.endUnderAChannel()?.forItsChannels() ?: ChannelEnd.InOrder(Side.Peer))
            },
        )
        if (channel.readyState == "open") opened()
    }

    private fun opened() {
        if (_state.value == DataChannelState.Connecting) _state.value = DataChannelState.Open(StreamId(maxOf(channel.id, 0)))
    }

    /** The first end stands. */
    private fun closed(end: ChannelEnd) {
        if (_state.value is DataChannelState.Closed) return
        _state.value = DataChannelState.Closed(end)
        _bufferedAmount.value = BufferedAmount.ZERO
        inbound.close()
    }

    private fun readBufferedAmount() {
        if (_state.value is DataChannelState.Closed) return
        val amount = channel.bufferedAmount
        // The browser tells of one threshold at a time: the next one that anybody waits for.
        channel.tellWhenBufferedAmountIs(if (amount > LOW_WATER) LOW_WATER else 0.0)
        _bufferedAmount.value = BufferedAmount(amount.toLong())
    }

    /** Waits for [ready], and throws when the connection fails first: nobody but the application can bring it back. */
    private suspend fun awaitUnlessFailed(ready: (BufferedAmount, DataChannelState) -> Boolean) {
        val state =
            combine(_bufferedAmount, _state, owner.connectionState) { amount, s, c -> Triple(ready(amount, s), s, c) }
                .first { (isReady, s, c) -> isReady || s is DataChannelState.Closed || c is PeerConnectionState.Failed }
        val (isReady, now, connection) = state
        if (!isReady && now !is DataChannelState.Closed) throw WebRtcException((connection as PeerConnectionState.Failed).reason.kind())
    }

    override suspend fun awaitBufferedAmountLow(threshold: BufferedAmount) {
        // The state flow is told at two marks only, so what lies between them is looked at here.
        readBufferedAmount()
        if (_bufferedAmount.value > threshold) channel.tellWhenBufferedAmountIs(threshold.bytes.toDouble())
        awaitUnlessFailed { amount, _ -> amount <= threshold }
        (_state.value as? DataChannelState.Closed)?.end?.unlessInOrder()
    }

    override suspend fun send(text: CharSequence) = send(DataChannelPayload.Text(text))

    override suspend fun send(bytes: ReadBuffer) = send(DataChannelPayload.Binary(bytes))

    private suspend fun send(message: DataChannelPayload) {
        // The browser queues without bound and then throws, so the waiting is here. It resumes at the low mark, as the native one does.
        if (_state.value == DataChannelState.Connecting) awaitUnlessFailed { _, s -> s != DataChannelState.Connecting }
        if (_bufferedAmount.value.bytes > HIGH_WATER) awaitUnlessFailed { amount, _ -> amount.bytes <= LOW_WATER }
        (_state.value as? DataChannelState.Closed)?.let { throw WebRtcException(it.end.kind()) }
        (owner.connectionState.value as? PeerConnectionState.Failed)?.let { throw WebRtcException(it.reason.kind()) }
        tooLarge(message.wireByteCount)?.let { throw WebRtcException(WebRtcErrorKind.UsedWrongly.MessageTooLarge(it)) }
        val answer =
            when (message) {
                // A JavaScript string and no encoded buffer: this is what makes the peer's `event.data` a string.
                is DataChannelPayload.Text -> channel.send(message.text.toString())
                is DataChannelPayload.Binary -> channel.send(message.bytes)
            }
        if (answer is BrowserAnswer.Refused) {
            throw WebRtcException(WebRtcErrorKind.UsedWrongly.RefusedByBrowser(browserErrorOf(answer.name)), BrowserRefusal(answer))
        }
        readBufferedAmount()
    }

    private fun tooLarge(size: Long): MessageRefusedReason? {
        val limit = owner.peerMessageLimit.value as? PeerMessageLimit.Advertised ?: return null
        return if (size > limit.bytes) MessageRefusedReason.ExceedsAdvertisedLimit(size, limit.bytes) else null
    }

    override suspend fun receiveEach(handle: suspend (ReceivedMessage) -> Unit): ChannelEnd {
        for (message in inbound) message.lendTo(handle)
        return (_state.first { it is DataChannelState.Closed } as DataChannelState.Closed).end
    }

    override suspend fun close() {
        closed(ChannelEnd.InOrder(Side.Here))
        channel.close()
    }

    private companion object {
        /** The marks a session of our own has by default (`SctpConfig`). */
        const val HIGH_WATER = 1024.0 * 1024
        const val LOW_WATER = 512.0 * 1024
    }
}

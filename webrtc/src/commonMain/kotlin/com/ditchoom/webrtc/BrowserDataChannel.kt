package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.Leases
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
@OptIn(ExternalPeerConnectionImplementation::class)
internal class BrowserDataChannel(
    override val config: DataChannelConfig,
    private val channel: BrowserChannel,
    private val owner: BrowserPeerConnection,
) : DataChannel {
    private val inbound = Channel<DataChannelPayload>(Channel.UNLIMITED)
    private val lender = Leases.stripe()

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

                override fun onClose() {
                    val byWhom = if (_state.value == DataChannelState.Closing) Side.Here else Side.Peer
                    closed(owner.endUnderAChannel()?.forItsChannels() ?: ChannelEnd.Closed(byWhom))
                }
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

    /** Its connection is over. A browser closes the channels with it and need not say so to each. */
    fun connectionOver(end: ConnectionEnd) = closed(end.forItsChannels())

    private fun readBufferedAmount() {
        if (_state.value is DataChannelState.Closed) return
        val amount = channel.bufferedAmount
        // The browser tells of one threshold at a time: the next one that anybody waits for.
        channel.tellWhenBufferedAmountIs(if (amount > LOW_WATER) LOW_WATER else 0.0)
        _bufferedAmount.value = BufferedAmount(amount.toLong())
    }

    /** Waits for [ready], and throws when the path is lost first: nobody but the application can bring it back. */
    private suspend fun awaitUnlessLost(ready: (BufferedAmount, DataChannelState) -> Boolean) {
        val state =
            combine(_bufferedAmount, _state, owner.connectionState) { amount, s, c -> Triple(ready(amount, s), s, c) }
                .first { (isReady, s, c) -> isReady || s is DataChannelState.Closed || c is PeerConnectionState.Lost }
        val (isReady, now, connection) = state
        if (!isReady && now !is DataChannelState.Closed) throw WebRtcException((connection as PeerConnectionState.Lost).why.kind())
    }

    override suspend fun awaitBufferedAmountLow(threshold: BufferedAmount) {
        // The state flow is told at two marks only, so what lies between them is looked at here.
        readBufferedAmount()
        if (_bufferedAmount.value > threshold) channel.tellWhenBufferedAmountIs(threshold.bytes.toDouble())
        awaitUnlessLost { amount, _ -> amount <= threshold }
        (_state.value as? DataChannelState.Closed)?.end?.unlessClosed()
    }

    override suspend fun send(text: CharSequence) = send(DataChannelPayload.Text(text))

    override suspend fun send(bytes: ReadBuffer) = send(DataChannelPayload.Binary(bytes))

    private suspend fun send(message: DataChannelPayload) {
        // The browser queues without bound and then throws, so the waiting is here. It resumes at the low mark, as the native one does.
        if (_state.value == DataChannelState.Connecting) awaitUnlessLost { _, s -> s != DataChannelState.Connecting }
        if (_bufferedAmount.value.bytes > HIGH_WATER) awaitUnlessLost { amount, _ -> amount.bytes <= LOW_WATER }
        (_state.value as? DataChannelState.Closed)?.let { throw WebRtcException(it.end.kind()) }
        if (_state.value == DataChannelState.Closing) throw WebRtcException(WebRtcErrorKind.Closed(Side.Here))
        (owner.connectionState.value as? PeerConnectionState.Lost)?.let { throw WebRtcException(it.why.kind()) }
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
        for (message in inbound) if (closedHere()) message.release() else message.lendTo(lender, BufferFactory.Default, handle)
        return awaitClosed()
    }

    override suspend fun close() {
        if (_state.value == DataChannelState.Closing || _state.value is DataChannelState.Closed) return
        _state.value = DataChannelState.Closing
        inbound.close()
        while (true) (inbound.tryReceive().getOrNull() ?: break).release()
        channel.close()
    }

    /** Whether this side has closed the channel or its connection: then nothing more is handed to the application. */
    private fun closedHere(): Boolean =
        when (val s = _state.value) {
            DataChannelState.Closing -> true
            is DataChannelState.Closed -> s.end.kind() == WebRtcErrorKind.Closed(Side.Here)
            DataChannelState.Connecting, is DataChannelState.Open -> false
        }

    private companion object {
        /** The marks a session of our own has by default (`SctpConfig`). */
        const val HIGH_WATER = 1024.0 * 1024
        const val LOW_WATER = 512.0 * 1024
    }
}

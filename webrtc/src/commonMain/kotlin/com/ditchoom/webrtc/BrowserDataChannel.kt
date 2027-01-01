package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.BufferedAmount
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedReason
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sctp.datachannel.UnreadMessages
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
    private val unread = UnreadMessages(DataChannelPayload::release)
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

                override fun onMessage(message: DataChannelPayload) = unread.add(message)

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
        unread.noMore()
    }

    /** Whether it is over and nothing of it is unread. */
    val isGone: Boolean get() = _state.value is DataChannelState.Closed && unread.isOver

    /** The application has closed [what]: nothing more is handed to it. */
    fun abandon(what: UnreadMessages.End.GivenBack) = unread.abandon(what)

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
        if (!isReady &&
            now !is DataChannelState.Closed
        ) {
            throw WebRtcException(WebRtcErrorKind.PathLost((connection as PeerConnectionState.Lost).why))
        }
    }

    override suspend fun awaitBufferedAmountLow(threshold: BufferedAmount): Outcome<Unit, BufferNotAwaited> =
        try {
            awaitLow(threshold)
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.bufferNotAwaited())
        }

    private suspend fun awaitLow(threshold: BufferedAmount) {
        // The state flow is told at two marks only, so what lies between them is looked at here.
        readBufferedAmount()
        if (_bufferedAmount.value > threshold) channel.tellWhenBufferedAmountIs(threshold.bytes.toDouble())
        awaitUnlessLost { amount, _ -> amount <= threshold }
        (_state.value as? DataChannelState.Closed)?.end?.unlessClosed()
    }

    override suspend fun send(text: CharSequence): Outcome<Unit, MessageNotSent> = send(DataChannelPayload.Text(text))

    override suspend fun send(bytes: ReadBuffer): Outcome<Unit, MessageNotSent> = send(DataChannelPayload.Binary(bytes))

    private suspend fun send(message: DataChannelPayload): Outcome<Unit, MessageNotSent> =
        try {
            sendOrThrow(message)
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.messageNotSent())
        }

    private suspend fun sendOrThrow(message: DataChannelPayload) {
        // The browser queues without bound and then throws, so the waiting is here. It resumes at the low mark, as the native one does.
        if (_state.value == DataChannelState.Connecting) awaitUnlessLost { _, s -> s != DataChannelState.Connecting }
        if (_bufferedAmount.value.bytes > HIGH_WATER) awaitUnlessLost { amount, _ -> amount.bytes <= LOW_WATER }
        (_state.value as? DataChannelState.Closed)?.let { throw WebRtcException(it.end.kind()) }
        if (_state.value == DataChannelState.Closing) throw WebRtcException(ChannelEnd.Closed(Side.Here).kind())
        (owner.connectionState.value as? PeerConnectionState.Lost)?.let { throw WebRtcException(WebRtcErrorKind.PathLost(it.why)) }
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
        val reading = unread.each { it.lendTo(lender, BufferFactory.Default, handle) }
        return reading.of(awaitClosed())
    }

    override suspend fun close() {
        abandon(UnreadMessages.End.GivenBack.Channel)
        if (_state.value == DataChannelState.Closing || _state.value is DataChannelState.Closed) return
        _state.value = DataChannelState.Closing
        channel.close()
    }

    private companion object {
        /** The marks a session of our own has by default (`SctpConfig`). */
        const val HIGH_WATER = 1024.0 * 1024
        const val LOW_WATER = 512.0 * 1024
    }
}

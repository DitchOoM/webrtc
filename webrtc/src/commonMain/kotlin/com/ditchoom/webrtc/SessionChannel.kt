package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.sctp.datachannel.AssociationEnd
import com.ditchoom.webrtc.sctp.datachannel.BufferedAmount
import com.ditchoom.webrtc.sctp.datachannel.ChannelEnding
import com.ditchoom.webrtc.sctp.datachannel.ChannelListener
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConnection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedException
import com.ditchoom.webrtc.sctp.datachannel.SctpClosedException
import com.ditchoom.webrtc.sctp.datachannel.UnreadMessages
import com.ditchoom.webrtc.sctp.datachannel.WaitingMessages
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/** The data channels of a session whose peer is verified; [endOf] says, on the loop, what an end of theirs means for the connection. */
internal class ChannelsOnWire(
    val machine: DataChannelMachine,
    val endOf: (AssociationEnd) -> ConnectionEnd,
)

/** A [DataChannel] of a [NativePeerConnection] in the state [connection]. It has no stream until [open], or [onOpened] for one of the peer's. */
@OptIn(ExternalPeerConnectionImplementation::class, ExperimentalCoroutinesApi::class)
internal class SessionChannel(
    override val config: DataChannelConfig,
    private val connection: StateFlow<PeerConnectionState>,
    private val leaving: Leaving = Leaving(),
    private val factory: BufferFactory = BufferFactory.Default,
    private var endOf: (AssociationEnd) -> ConnectionEnd = NOTHING_ELSE_SAID,
) : DataChannel,
    ChannelListener {
    override val bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)
    override val waiting = WaitingMessages()

    private val _state = MutableStateFlow<DataChannelState>(DataChannelState.Connecting)
    override val state: StateFlow<DataChannelState> get() = _state

    private val lender = Leases.stripe()

    /** There before the state says open. */
    private val opened = CompletableDeferred<DataChannelConnection>()

    /** What it holds unread goes back when the application leaves. [onNothingUnread] withdraws that, and nothing else does. */
    private val unread = CompletableDeferred<DisposableHandle>()

    fun open(on: ChannelsOnWire) {
        endOf = on.endOf
        on.machine.open(config, this)
    }

    /** The connection ended before the channel got onto it. */
    fun connectionOver(end: ConnectionEnd) = closed(end.forItsChannels())

    override fun onOpened(connection: DataChannelConnection) {
        opened.complete(connection)
        unread.complete(leaving.atItsBeginning { connection.abandon(UnreadMessages.End.GivenBack.Connection) })
        // Closed before it was open: then nobody uses it.
        if (!_state.compareAndSet(DataChannelState.Connecting, DataChannelState.Open(connection.streamId))) connection.close()
    }

    override fun onClosed(ending: ChannelEnding) {
        closed(
            when (ending) {
                ChannelEnding.ClosedHere -> ChannelEnd.Closed(Side.Here)
                ChannelEnding.ClosedByPeer -> ChannelEnd.Closed(Side.Peer)
                is ChannelEnding.Refused -> ChannelEnd.Refused(ending.refusal)
                is ChannelEnding.AssociationOver -> endOf(ending.end).forItsChannels()
            },
        )
        endOf = NOTHING_ELSE_SAID // it holds the session, which goes while messages of it may stay
    }

    /** The first end stands. */
    private fun closed(end: ChannelEnd) {
        _state.update { if (it is DataChannelState.Closed) it else DataChannelState.Closed(end) }
        waiting.end()
    }

    override fun onNothingUnread() {
        if (unread.isCompleted) unread.getCompleted().dispose()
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
        if (_state.value == DataChannelState.Connecting) {
            val outcome = refusing { waiting.send(message, factory) { awaitUnlessLost { it != DataChannelState.Connecting } } }
            if (outcome == WaitingMessages.Outcome.Sent) return
            awaitUnlessLost { it != DataChannelState.Connecting }
        }
        when (val s = _state.value) {
            is DataChannelState.Closed -> throw WebRtcException(s.end.kind())
            DataChannelState.Closing -> throw WebRtcException(ChannelEnd.Closed(Side.Here).kind())
            DataChannelState.Connecting, is DataChannelState.Open -> Unit
        }
        refusing { opened.getCompleted().send(message) }
    }

    /** What the association throws, in the words of this module. */
    private inline fun <T> refusing(send: () -> T): T =
        try {
            send()
        } catch (e: MessageRefusedException) {
            throw WebRtcException(WebRtcErrorKind.UsedWrongly.MessageTooLarge(e.reason), e)
        } catch (e: SctpClosedException) {
            throw closedMeanwhile(e)
        }

    /** The channel knows its end by now, unless the association is only shutting down: then its owner said why. */
    private fun closedMeanwhile(e: SctpClosedException): WebRtcException =
        when (val s = _state.value) {
            is DataChannelState.Closed -> WebRtcException(s.end.kind(), e)
            DataChannelState.Closing -> WebRtcException(ChannelEnd.Closed(Side.Here).kind(), e)
            DataChannelState.Connecting, is DataChannelState.Open ->
                e.cause as? WebRtcException ?: WebRtcException(WebRtcErrorKind.Closed(Side.Here), e)
        }

    /** Waits for [ready], and throws when the path is lost first: nobody but the application can bring it back. */
    private suspend fun awaitUnlessLost(ready: (DataChannelState) -> Boolean) {
        val waited =
            combine(_state, connection) { s, c -> if (ready(s)) Waited.Ready else (c as? PeerConnectionState.Lost)?.let(Waited::Lost) }
                .first { it != null }
        if (waited is Waited.Lost) throw WebRtcException(WebRtcErrorKind.PathLost(waited.state.why))
    }

    private sealed interface Waited {
        data object Ready : Waited

        class Lost(
            val state: PeerConnectionState.Lost,
        ) : Waited
    }

    override suspend fun awaitBufferedAmountLow(threshold: BufferedAmount): Outcome<Unit, BufferNotAwaited> =
        try {
            awaitLow(threshold)
            Outcome.Ok
        } catch (e: WebRtcException) {
            Outcome.failed(e.bufferNotAwaited())
        }

    private suspend fun awaitLow(threshold: BufferedAmount) {
        val outcome =
            combine(bufferedAmount, _state, connection) { amount, s, c ->
                when {
                    s is DataChannelState.Closed -> s
                    amount <= threshold -> Waited.Ready
                    else -> (c as? PeerConnectionState.Lost)?.let(Waited::Lost)
                }
            }.first { it != null }
        when (outcome) {
            is DataChannelState.Closed -> outcome.end.unlessClosed()
            is Waited.Lost -> throw WebRtcException(WebRtcErrorKind.PathLost(outcome.state.why))
        }
    }

    override suspend fun receiveEach(handle: suspend (ReceivedMessage) -> Unit): ChannelEnd {
        _state.first { it != DataChannelState.Connecting }
        if (!opened.isCompleted) return awaitClosed()
        val reading = opened.getCompleted().receiveEach { it.lendTo(lender, factory, handle) }
        return reading.of(awaitClosed())
    }

    override suspend fun close() {
        while (true) {
            val before = _state.value
            val after =
                when (before) {
                    DataChannelState.Connecting -> DataChannelState.Closed(ChannelEnd.Closed(Side.Here)) // nothing was sent on it
                    is DataChannelState.Open -> DataChannelState.Closing
                    DataChannelState.Closing -> return
                    is DataChannelState.Closed -> {
                        if (opened.isCompleted) opened.getCompleted().abandon(UnreadMessages.End.GivenBack.Channel)
                        return
                    }
                }
            if (!_state.compareAndSet(before, after)) continue
            if (after == DataChannelState.Closing) {
                opened.getCompleted().close()
            } else {
                waiting.end()
            }
            return
        }
    }

    private companion object {
        val NOTHING_ELSE_SAID: (AssociationEnd) -> ConnectionEnd = { ConnectionEnd.Closed(Side.Here) }
    }
}

/** A [channel] the peer opens: the application gets it from [arrived] once it is open. */
@OptIn(ExternalPeerConnectionImplementation::class)
internal class ArrivingChannel(
    private val channel: SessionChannel,
    private val arrived: SendChannel<DataChannel>,
) : ChannelListener by channel {
    override fun onOpened(connection: DataChannelConnection) {
        channel.onOpened(connection)
        arrived.trySend(channel)
    }
}

/** A channel that was closed still sends what it has taken; under any other end it is lost. */
internal fun ChannelEnd.unlessClosed() {
    if (this !is ChannelEnd.Closed) throw WebRtcException(kind())
}

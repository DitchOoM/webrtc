package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
@OptIn(ExternalRtcPeerConnectionImplementation::class, ExperimentalCoroutinesApi::class)
internal class SessionChannel(
    override val config: DataChannelConfig,
    private val connection: StateFlow<PeerConnectionState>,
    private var endOf: (AssociationEnd) -> ConnectionEnd = { ConnectionEnd.ClosedHere },
) : DataChannel,
    ChannelListener {
    override val bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)

    private val _state = MutableStateFlow<DataChannelState>(DataChannelState.Connecting)
    override val state: StateFlow<DataChannelState> get() = _state

    /** There before the state says open. */
    private val opened = CompletableDeferred<DataChannelConnection>()

    fun open(on: ChannelsOnWire) {
        endOf = on.endOf
        on.machine.open(config, this)
    }

    /** The connection ended before the channel got onto it. */
    fun connectionOver(end: ConnectionEnd) = closed(end.forItsChannels())

    override fun onOpened(connection: DataChannelConnection) {
        opened.complete(connection)
        // Closed before it was open: then nobody uses it.
        if (!_state.compareAndSet(DataChannelState.Connecting, DataChannelState.Open(connection.streamId))) connection.close()
    }

    override fun onClosed(ending: ChannelEnding) =
        closed(
            when (ending) {
                ChannelEnding.ClosedHere -> ChannelEnd.InOrder(Side.Here)
                ChannelEnding.ClosedByPeer -> ChannelEnd.InOrder(Side.Peer)
                is ChannelEnding.Refused -> ChannelEnd.Failed(WebRtcErrorKind.UsedWrongly.ChannelRefused(ending.refusal))
                is ChannelEnding.AssociationOver -> endOf(ending.end).forItsChannels()
            },
        )

    /** The first end stands. */
    private fun closed(end: ChannelEnd) = _state.update { if (it is DataChannelState.Closed) it else DataChannelState.Closed(end) }

    override suspend fun send(text: CharSequence) = send(DataChannelPayload.Text(text))

    override suspend fun send(bytes: ReadBuffer) = send(DataChannelPayload.Binary(bytes))

    private suspend fun send(message: DataChannelPayload) {
        if (_state.value == DataChannelState.Connecting) awaitUnlessFailed { it != DataChannelState.Connecting }
        val over = _state.value as? DataChannelState.Closed
        if (over != null) throw WebRtcException(over.end.kind())
        try {
            opened.getCompleted().send(message)
        } catch (e: MessageRefusedException) {
            throw WebRtcException(WebRtcErrorKind.UsedWrongly.MessageTooLarge(e.reason), e)
        } catch (e: SctpClosedException) {
            throw closedMeanwhile(e)
        }
    }

    /** The channel knows its end by now, unless the association is only shutting down: then its owner said why. */
    private fun closedMeanwhile(e: SctpClosedException): WebRtcException =
        when (val s = _state.value) {
            is DataChannelState.Closed -> WebRtcException(s.end.kind(), e)
            DataChannelState.Connecting, is DataChannelState.Open ->
                e.cause as? WebRtcException ?: WebRtcException(WebRtcErrorKind.ClosedHere, e)
        }

    /** Waits for [ready], and throws when the connection fails first: nobody but the application can bring it back. */
    private suspend fun awaitUnlessFailed(ready: (DataChannelState) -> Boolean) {
        val failed =
            combine(_state, connection) { s, c -> if (ready(s)) Waited.Ready else (c as? PeerConnectionState.Failed)?.let(Waited::Failed) }
                .first { it != null }
        if (failed is Waited.Failed) throw WebRtcException(failed.state.reason.kind())
    }

    private sealed interface Waited {
        data object Ready : Waited

        class Failed(
            val state: PeerConnectionState.Failed,
        ) : Waited
    }

    override suspend fun awaitBufferedAmountLow(threshold: BufferedAmount) {
        val outcome =
            combine(bufferedAmount, _state, connection) { amount, s, c ->
                when {
                    s is DataChannelState.Closed -> s
                    amount <= threshold -> Waited.Ready
                    else -> (c as? PeerConnectionState.Failed)?.let(Waited::Failed)
                }
            }.first { it != null }
        when (outcome) {
            is DataChannelState.Closed -> outcome.end.unlessInOrder()
            is Waited.Failed -> throw WebRtcException(outcome.state.reason.kind())
        }
    }

    override suspend fun receiveEach(handle: suspend (ReceivedMessage) -> Unit): ChannelEnd {
        _state.first { it != DataChannelState.Connecting }
        if (opened.isCompleted) opened.getCompleted().receive().collect { it.lendTo(handle) }
        return (_state.first { it is DataChannelState.Closed } as DataChannelState.Closed).end
    }

    override suspend fun close() {
        if (!_state.compareAndSet(DataChannelState.Connecting, DataChannelState.Closed(ChannelEnd.InOrder(Side.Here))) &&
            opened.isCompleted
        ) {
            opened.getCompleted().close()
        }
    }
}

/** A channel that was closed still sends what it has taken; under any other end it is lost. */
internal fun ChannelEnd.unlessInOrder() {
    if (this !is ChannelEnd.InOrder) throw WebRtcException(kind())
}

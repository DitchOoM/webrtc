package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/** Hands a channel over when it opens, and remembers how it ended. */
internal class RecordingListener(
    private val opened: (DataChannelConnection) -> Unit = {},
    private val refused: (Throwable) -> Unit = {},
) : ChannelListener {
    override val bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)
    override val waiting = WaitingMessages()
    val ended = CompletableDeferred<ChannelEnding>()

    private val open = CompletableDeferred<DataChannelConnection>()

    /** Returns when the channel is open. */
    suspend fun opened() {
        open.await()
    }

    suspend fun connection(): DataChannelConnection = open.await()

    override fun onOpened(connection: DataChannelConnection) {
        open.complete(connection)
        opened(connection)
    }

    override fun onClosed(ending: ChannelEnding) {
        check(ended.complete(ending)) { "told twice" }
        refused(SctpClosedException(ending))
    }

    override fun onNothingUnread() = Unit
}

/** Keeps the channels the peer opens until a test takes them. */
internal class QueuedArrivals : ChannelArrivals {
    val channels = Channel<DataChannelConnection>(Channel.UNLIMITED)

    override fun onChannel(config: DataChannelConfig): ChannelListener = RecordingListener({ channels.trySend(it) })

    override fun onNoMoreChannels() {
        channels.close()
    }
}

/** The next channel the peer opens, of a machine made with [QueuedArrivals]. */
internal suspend fun DataChannelMachine.accept(): DataChannelConnection = (arrivals as QueuedArrivals).channels.receive()

/** @throws SctpClosedException when it does not open. */
internal suspend fun DataChannelMachine.open(config: DataChannelConfig): DataChannelConnection {
    val channel = CompletableDeferred<DataChannelConnection>()
    open(config, RecordingListener({ channel.complete(it) }, { channel.completeExceptionally(it) }))
    return channel.await()
}

internal suspend fun DataChannelConnection.send(bytes: ReadBuffer) = send(DataChannelPayload.Binary(bytes))

internal suspend fun DataChannelConnection.send(text: String) = send(DataChannelPayload.Text(text))

/** What arrives, for a test that collects. Each message is the collector's. */
internal fun DataChannelConnection.receive(): Flow<DataChannelPayload> = flow { receiveEach { emit(it) } }

/** How it ended, once it has. */
internal suspend fun DataChannelConnection.ending(): ChannelEnding = (listener as RecordingListener).ended.await()

internal val DataChannelConnection.bufferedAmount: StateFlow<BufferedAmount> get() = listener.bufferedAmount

internal suspend fun DataChannelConnection.awaitBufferedAmountLow(threshold: BufferedAmount = BufferedAmount.ZERO) {
    bufferedAmount.first { it <= threshold }
}

internal val SctpClosedException.refusal: DataChannelOpenRefusal get() = (ending as ChannelEnding.Refused).refusal

package com.ditchoom.webrtc

import com.ditchoom.webrtc.sctp.datachannel.ChannelStream
import com.ditchoom.webrtc.sctp.datachannel.Connection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.MessageFate
import com.ditchoom.webrtc.sctp.datachannel.SctpClosedException
import com.ditchoom.webrtc.sctp.datachannel.SendFailedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * The data channels asked for before the peer was verified, in the order they were asked for. Each is opened by [bindTo] or told by
 * [end] that it never will be, also one that is on its way between the two.
 */
internal class WaitingChannels {
    private var cause: PeerConnectionClosedException = PeerConnectionClosedException(ConnectionEnd.Closed)
    private val waiting = Channel<WaitingChannel>(Channel.UNLIMITED, onUndeliveredElement = { it.fail(SctpClosedException(null, cause)) })

    /** What comes back stands for the channel and becomes it when the peer is verified. @throws PeerConnectionClosedException after [end]. */
    fun add(config: DataChannelConfig): Connection<DataChannelPayload> {
        val channel = WaitingChannel(config)
        if (waiting.trySend(channel).isFailure) throw cause
        return channel
    }

    /** Opens on [machine] what waits and what still comes, until [end]. */
    suspend fun bindTo(machine: DataChannelMachine) {
        for (channel in waiting) channel.bind(machine)
    }

    /** [cause] is written before the queue is closed, so whoever finds it closed finds the cause as well. */
    fun end(cause: PeerConnectionClosedException) {
        this.cause = cause
        waiting.cancel()
    }
}

/** A data channel asked for before the peer was verified: it becomes the real one when [bind] succeeds. */
@OptIn(ExperimentalCoroutinesApi::class)
private class WaitingChannel(
    private val config: DataChannelConfig,
) : Connection<DataChannelPayload> {
    private val real = CompletableDeferred<Connection<DataChannelPayload>>()

    override val stream: ChannelStream
        get() = if (real.isCompleted && !real.isCancelled) real.getCompleted().stream else ChannelStream.None

    override suspend fun send(message: DataChannelPayload) {
        val channel =
            try {
                real.await()
            } catch (over: SctpClosedException) {
                throw SendFailedException(MessageFate.NotSent, over.reason, over.cause)
            }
        channel.send(message)
    }

    override fun receive(): Flow<DataChannelPayload> = flow { emitAll(real.await().receive()) }

    override suspend fun close() {
        // Closed before it was opened: whoever waits on it is told, and [bind] closes what it opens.
        if (!real.completeExceptionally(SctpClosedException(null)) && !real.isCancelled) real.getCompleted().close()
    }

    suspend fun bind(machine: DataChannelMachine) {
        try {
            val connection = machine.open(config)
            if (!real.complete(connection)) connection.close()
        } catch (e: CancellationException) {
            fail(SctpClosedException(null))
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            fail(e)
        }
    }

    fun fail(cause: Throwable) {
        real.completeExceptionally(cause)
    }
}

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.StreamId
import kotlinx.coroutines.flow.Flow
import kotlin.jvm.JvmInline

// The four small seam interfaces the data-channel layer was written against in buffer 6 (`buffer-flow`, retired
// in buffer 7). Copied unchanged so the layer keeps its shape; whether the data channel should instead sit on
// socket's own link or machine types is an open API question (see the a12 report), not decided here.

/** Sends messages of type [T]. */
fun interface Sender<in T> {
    suspend fun send(message: T)

    suspend fun close() {}
}

/** Receives messages of type [T] as a cold flow. */
fun interface Receiver<out T> {
    fun receive(): Flow<T>
}

/** Which SCTP stream a connection has. */
sealed interface ChannelStream {
    /** No stream: the peer is not connected yet, or the channel ended before it got one. */
    data object None : ChannelStream

    /** [id], which the peer knows it by as well. */
    @JvmInline
    value class Open(
        val id: StreamId,
    ) : ChannelStream
}

/** Both directions of one stream. */
interface Connection<T> :
    Sender<T>,
    Receiver<T> {
    /** The SCTP stream this connection runs on. */
    val stream: ChannelStream

    override suspend fun close()
}

/** Opens and accepts streams on one underlying association. */
interface StreamMux<T> {
    suspend fun openBidirectional(): Connection<T>

    suspend fun openUnidirectional(): Sender<T>

    suspend fun acceptBidirectional(): Connection<T>

    suspend fun acceptUnidirectional(): Receiver<T>
}

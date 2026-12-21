package com.ditchoom.webrtc.sctp.datachannel

import kotlinx.coroutines.flow.Flow

// The four small seam interfaces the data-channel layer was written against in buffer 6 (`buffer-flow`, retired
// in buffer 7). Copied unchanged so the layer keeps its shape; whether the data channel should instead sit on
// socket's own link or machine types is an open API question (see the a12 report), not decided here.

/** Sends messages of type [T]. */
fun interface Sender<in T> {
    suspend fun send(message: T)

    suspend fun close() {}

    val id: Long get() = 0L
}

/** Receives messages of type [T] as a cold flow. */
fun interface Receiver<out T> {
    fun receive(): Flow<T>
}

/** Both directions of one stream. */
interface Connection<T> :
    Sender<T>,
    Receiver<T> {
    override val id: Long

    override suspend fun close()
}

/** Opens and accepts streams on one underlying association. */
interface StreamMux<T> {
    suspend fun openBidirectional(): Connection<T>

    suspend fun openUnidirectional(): Sender<T>

    suspend fun acceptBidirectional(): Connection<T>

    suspend fun acceptUnidirectional(): Receiver<T>
}

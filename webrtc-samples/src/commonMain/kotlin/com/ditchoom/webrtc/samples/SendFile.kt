package com.ditchoom.webrtc.samples

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.ChannelEnd
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.RtcPeerConnection
import com.ditchoom.webrtc.createDataChannel

/** What became of a file on the receiving side. */
sealed interface Received {
    class Complete(
        val bytes: Long,
    ) : Received

    /** Only [bytes] of it came, for [why]. */
    class Truncated(
        val bytes: Long,
        val why: ChannelEnd,
    ) : Received
}

/**
 * Sends [chunks] as one file. [ReadBuffer]s may be used again as soon as the next one is asked for. The pace is the receiver's: `send` waits
 * while too much is on its way. [progress] gets what has left this side.
 */
suspend fun sendFile(
    pc: RtcPeerConnection,
    name: String,
    chunks: Iterator<ReadBuffer>,
    progress: (Long) -> Unit,
) {
    val file = pc.createDataChannel(name)
    var taken = 0L
    for (chunk in chunks) {
        taken += chunk.remaining()
        file.send(chunk)
        progress(taken - file.bufferedAmount.value.bytes)
    }
    file.close() // the end of the file; what was sent still arrives
}

/** Receives one file. A connection that ends in the middle of it is not mistaken for the end of the file. */
suspend fun receiveFile(
    file: DataChannel,
    write: (ReadBuffer) -> Unit,
): Received {
    var bytes = 0L
    val end =
        file.receiveEach { message ->
            if (message is ReceivedMessage.Binary) {
                bytes += message.size
                write(message.bytes)
            }
        }
    return if (end is ChannelEnd.InOrder) Received.Complete(bytes) else Received.Truncated(bytes, end)
}

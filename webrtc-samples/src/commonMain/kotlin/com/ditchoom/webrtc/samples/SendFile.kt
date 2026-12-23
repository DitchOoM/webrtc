@file:Suppress("ktlint:standard:filename")

package com.ditchoom.webrtc.samples

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Lent
import com.ditchoom.webrtc.ChannelEnd
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.ReceivedOne
import com.ditchoom.webrtc.Side
import com.ditchoom.webrtc.awaitClosed
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.receiveOne

/** What became of a file, on either side. */
sealed interface FileOutcome {
    data object Complete : FileOutcome

    /** Only [bytes] of it came, and then the channel ended as [end] says. A sender knows no number. */
    class Broken(
        val bytes: Long,
        val end: ChannelEnd,
    ) : FileOutcome
}

/**
 * Sends a file of [size] bytes in [chunks], each of which may be used again as soon as the next one is asked for. The length goes first: a channel
 * that closes says that everything *sent* has arrived, and only the length says whether that was the file. The pace is the receiver's, because
 * `send` waits while too much is on its way. [progress] gets what has left this side.
 *
 * It returns when the peer has everything, or when it never will.
 */
suspend fun sendFile(
    pc: PeerConnection,
    name: String,
    size: Long,
    chunks: Iterator<ReadBuffer>,
    progress: (Long) -> Unit,
): FileOutcome {
    val file = pc.createDataChannel(name)
    file.send("$size")
    var taken = 0L
    for (chunk in chunks) {
        taken += chunk.remaining()
        file.send(chunk)
        progress(taken - file.bufferedAmount.value.bytes)
    }
    file.close()
    val end = file.awaitClosed()
    return if (end == ChannelEnd.Closed(Side.Here)) FileOutcome.Complete else FileOutcome.Broken(taken, end)
}

/** Receives one file. Neither a connection that ends in the middle of it nor a sender that gives up is mistaken for the end of the file. */
suspend fun receiveFile(
    file: DataChannel,
    write: (Lent) -> Unit,
): FileOutcome {
    val size =
        when (val first = file.receiveOne { message -> (message as? ReceivedMessage.Text)?.text?.toLongOrNull() ?: -1 }) {
            is ReceivedOne.Message -> first.value
            is ReceivedOne.Ended -> return FileOutcome.Broken(0, first.end)
        }
    var bytes = 0L
    val end =
        file.receiveEach { message ->
            if (message is ReceivedMessage.Binary) {
                bytes += message.size
                write(message.bytes)
            }
        }
    return if (bytes == size) FileOutcome.Complete else FileOutcome.Broken(bytes, end)
}

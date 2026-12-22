package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload

/** A message of the peer's, in [DataChannel.receiveEach]. It is a text or it is bytes, as the peer sent it. */
public sealed interface ReceivedMessage {
    /** A text. It is ordinary memory and may be kept. */
    public class Text internal constructor(
        public val text: String,
    ) : ReceivedMessage {
        override fun toString(): String = "Text(${text.length} chars)"
    }

    /** Bytes, in memory that is lent until the block ends. */
    public class Binary internal constructor(
        private val lent: ReadBuffer,
    ) : ReceivedMessage {
        private var over = false

        public val size: Int = lent.remaining()

        /** @throws IllegalStateException after the block: the memory holds another message by then. [copy] what is to be kept. */
        public val bytes: ReadBuffer
            get() {
                check(!over) { "this message was lent until its block ended; copy() keeps one" }
                return lent
            }

        /** What is left to read of [bytes], in ordinary memory that nobody has to give back. */
        public fun copy(): ReadBuffer {
            val from = bytes
            val at = from.position()
            val kept = BufferFactory.managed().allocate(from.remaining().bytes, ByteOrder.BIG_ENDIAN)
            kept.write(from)
            from.position(at)
            kept.resetForRead()
            return kept
        }

        internal fun end() {
            over = true
        }

        override fun toString(): String = "Binary($size bytes)"
    }
}

/** Lends this message to [handle], and gives its memory back afterwards, whatever [handle] does. */
internal suspend fun DataChannelPayload.lendTo(handle: suspend (ReceivedMessage) -> Unit) {
    val message =
        when (this) {
            is DataChannelPayload.Text -> ReceivedMessage.Text(text.toString())
            is DataChannelPayload.Binary -> ReceivedMessage.Binary(bytes)
        }
    try {
        handle(message)
    } finally {
        (message as? ReceivedMessage.Binary)?.end()
        release()
    }
}

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.Lent
import com.ditchoom.io.chunk.Leases
import com.ditchoom.outcome.Outcome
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
        /**
         * What the peer sent, to be read inside the block. Every read looks whether the block is still running: one afterwards throws
         * [LentAfterScope][com.ditchoom.io.LentAfterScope], and never reads another message's bytes. [copy] what is to be kept.
         * A look costs a few nanoseconds, so a large message is read in one step (`readInto`) rather than byte by byte.
         */
        public val bytes: Lent,
        private val factory: BufferFactory,
    ) : ReceivedMessage {
        public val size: Int = bytes.remaining

        /**
         * Reads what is left of [bytes] into memory of the application's own, from the factory the connection has ([OwnStackConfig.bufferFactory])
         * or from [into]. From a pool it has to be given back.
         */
        public fun copy(into: BufferFactory = factory): PlatformBuffer = bytes.copy(into)

        override fun toString(): String = "Binary($size bytes)"
    }
}

/** Sends what is left to read of a message that was received, inside its block. */
public suspend fun DataChannel.send(bytes: Lent): Outcome<Unit, MessageNotSent> = send(bytes.unguarded())

/** Lends this message to [handle], and gives its memory back afterwards, whatever [handle] does. */
internal suspend fun DataChannelPayload.lendTo(
    lender: Int,
    factory: BufferFactory,
    handle: suspend (ReceivedMessage) -> Unit,
) {
    try {
        when (this) {
            is DataChannelPayload.Text -> handle(ReceivedMessage.Text(text.toString()))
            is DataChannelPayload.Binary -> {
                val lease = Leases.lend(bytes, lender)
                try {
                    handle(ReceivedMessage.Binary(Lent(lease), factory))
                } finally {
                    Leases.end(lease)
                }
            }
        }
    } finally {
        release()
    }
}

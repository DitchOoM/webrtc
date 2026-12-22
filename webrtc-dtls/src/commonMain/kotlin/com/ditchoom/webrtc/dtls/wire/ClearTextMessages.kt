package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.freeIfNeeded

/** What a fragment of a clear-text message brought. */
internal sealed interface Heard {
    /** The message is not whole, does not parse, or there is no room for it. */
    data object Nothing : Heard

    /** A message with a content nobody has sent under this number before. */
    class ForTheFirstTime(
        val message: HandshakeMessage,
    ) : Heard

    /** The peer said [message] again. */
    class Again(
        val message: HandshakeMessage,
    ) : Heard
}

/**
 * The handshake messages that came in clear text. Nobody has authenticated them, so one number can have come with several contents: the
 * peer's, and those of copies that were damaged on the way. Each different content that [parses] is kept, up to [perNumber] for a number and
 * [MAX_BYTES] together; what comes after that is dropped. The bodies belong to this until [close].
 */
internal class ClearTextMessages(
    factory: BufferFactory,
    private val perNumber: Int = 16,
    private val parses: (HandshakeMessage) -> Boolean,
) {
    private val reassembler = HandshakeReassembler(factory, DeliveryOrder.AsTheyComplete, LIMITS)
    private val kept = ArrayList<HandshakeMessage>()
    private var bytes = 0

    fun offer(fragment: HandshakeFragment): Heard {
        var heard: Heard = Heard.Nothing
        reassembler.offer(fragment) { heard = take(it) }
        return heard
    }

    fun numbered(number: Int): List<HandshakeMessage> = kept.filter { it.messageSeq == number }

    private fun take(message: HandshakeMessage): Heard {
        val same = numbered(message.messageSeq)
        val known = same.firstOrNull { it.says(message) }
        val hasRoom = same.size < perNumber && bytes + message.length <= MAX_BYTES
        if (known == null && hasRoom && parses(message)) {
            kept += message
            bytes += message.length
            return Heard.ForTheFirstTime(message)
        }
        message.body.freeIfNeeded()
        return if (known == null) Heard.Nothing else Heard.Again(known)
    }

    private fun HandshakeMessage.says(other: HandshakeMessage): Boolean =
        msgType == other.msgType && length == other.length && (0 until length).all { body.u8(it) == other.body.u8(it) }

    fun close() {
        reassembler.close()
        for (message in kept) message.body.freeIfNeeded()
        kept.clear()
    }

    companion object {
        const val MAX_BYTES = 32 * 1024

        /** Together with [HeldRecords], a peer that has proven nothing can make one handshake hold 96 KiB. */
        private val LIMITS = ReassemblyLimits(maxMessageBytes = MAX_BYTES, maxPendingBytes = MAX_BYTES, maxPendingMessages = 8)
    }
}

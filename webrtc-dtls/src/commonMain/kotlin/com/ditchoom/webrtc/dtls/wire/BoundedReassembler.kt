package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded

/**
 * What a [BoundedReassembler] may hold. The defaults take certificate chains and post-quantum key shares or certificates
 * (tens of kilobytes) and stay far below what would let a peer that has proven nothing exhaust memory.
 */
internal class ReassemblyLimits(
    val maxMessageBytes: Int = 32 * 1024,
    val maxPendingBytes: Int = 64 * 1024,
    val maxPendingMessages: Int = 16,
    val maxPiecesPerMessage: Int = 64,
) {
    init {
        require(maxMessageBytes in 1..maxPendingBytes) { "one message must fit the pending budget" }
        require(maxPendingMessages > 0 && maxPiecesPerMessage > 0) { "limits must be positive" }
    }
}

/** When a [BoundedReassembler] hands a whole message out. */
internal sealed interface DeliveryOrder {
    /** Each number once and in sequence, beginning with [first]. */
    class InSequence(
        val first: Int,
    ) : DeliveryOrder

    /** As soon as it is whole, whatever its number, and as often as it comes. For messages that prove nothing yet: the next one may differ. */
    data object AsTheyComplete : DeliveryOrder
}

/** One piece of message [sequence]: [bytes] belong at [offset] of a message of [total] bytes. [kind] is opaque here. */
internal class MessageFragment(
    val sequence: Int,
    val kind: Int,
    val total: Int,
    val offset: Int,
    val bytes: ReadBuffer,
)

/** A whole message. [bytes] is the receiver's to free. */
internal class ReassembledMessage(
    val sequence: Int,
    val kind: Int,
    val bytes: ReadBuffer,
)

/**
 * Puts fragmented, reordered and repeated messages back together and hands them out in [order], inside fixed
 * [limits]. It knows no protocol: a message is a number, a kind and bytes.
 *
 * A message has one kind, one length and one content. A fragment that contradicts what is pending starts the message again,
 * so a stray fragment costs one retransmission. When the byte budget is full, the message furthest ahead gives way, so the
 * next one in order always finds room.
 */
internal class BoundedReassembler(
    private val factory: BufferFactory,
    private val limits: ReassemblyLimits = ReassemblyLimits(),
    private val order: DeliveryOrder = DeliveryOrder.InSequence(0),
) {
    private class Assembly(
        val kind: Int,
        val total: Int,
        val buffer: PlatformBuffer,
    ) {
        /** Received byte ranges `[first, last)`, disjoint, not touching, ascending. */
        val pieces = ArrayList<IntRange>(1)
        val isComplete: Boolean get() = total == 0 || pieces.singleOrNull()?.let { it.first == 0 && it.last == total } == true
    }

    private val pending = HashMap<Int, Assembly>()
    private var pendingBytes = 0

    /** The lowest number that is still taken: everything below it was delivered. */
    var nextSequence: Int =
        when (order) {
            is DeliveryOrder.InSequence -> order.first
            DeliveryOrder.AsTheyComplete -> 0
        }
        private set

    fun isDelivered(sequence: Int): Boolean = sequence < nextSequence

    /**
     * Take one fragment (its bytes are copied) and [deliver] the messages that are ready now, one at a time: what
     * [deliver] does with one, such as [close], counts for the ones behind it.
     */
    fun offer(
        fragment: MessageFragment,
        deliver: (ReassembledMessage) -> Unit,
    ) {
        if (!isAcceptable(fragment)) return
        val existing = pending[fragment.sequence]
        if (existing != null && contradicts(existing, fragment)) discard(fragment.sequence)
        val assembly = pending[fragment.sequence] ?: open(fragment) ?: return
        store(assembly, fragment)
        when (order) {
            is DeliveryOrder.InSequence -> while (true) deliver(take(nextSequence)?.also { nextSequence++ } ?: return)
            DeliveryOrder.AsTheyComplete -> take(fragment.sequence)?.let(deliver)
        }
    }

    fun close() {
        for (sequence in pending.keys.toList()) discard(sequence)
    }

    private fun isAcceptable(fragment: MessageFragment): Boolean {
        val end = fragment.offset.toLong() + fragment.bytes.remaining()
        return fragment.sequence in nextSequence until nextSequence + limits.maxPendingMessages &&
            fragment.total in 0..limits.maxMessageBytes &&
            fragment.offset >= 0 &&
            end <= fragment.total &&
            (fragment.total == 0 || fragment.bytes.remaining() > 0)
    }

    private fun contradicts(
        assembly: Assembly,
        fragment: MessageFragment,
    ): Boolean {
        if (assembly.kind != fragment.kind || assembly.total != fragment.total) return true
        val start = fragment.offset
        val base = fragment.bytes.position()
        val end = start + fragment.bytes.remaining()
        for (piece in assembly.pieces) {
            for (at in maxOf(piece.first, start) until minOf(piece.last, end)) {
                if (assembly.buffer.get(at) != fragment.bytes.get(base + at - start)) return true
            }
        }
        return false
    }

    private fun open(fragment: MessageFragment): Assembly? {
        while (pendingBytes + fragment.total > limits.maxPendingBytes) {
            val furthest = pending.keys.max()
            if (furthest < fragment.sequence) return null
            discard(furthest)
        }
        val buffer = factory.allocate(maxOf(fragment.total, 1).bytes, ByteOrder.BIG_ENDIAN)
        pendingBytes += fragment.total
        return Assembly(fragment.kind, fragment.total, buffer).also { pending[fragment.sequence] = it }
    }

    private fun store(
        assembly: Assembly,
        fragment: MessageFragment,
    ) {
        val bytes = fragment.bytes
        if (bytes.remaining() == 0) return
        var start = fragment.offset
        var end = start + bytes.remaining()
        val touching = assembly.pieces.filter { it.first <= end && it.last >= start }
        if (touching.isEmpty() && assembly.pieces.size >= limits.maxPiecesPerMessage) return
        val position = bytes.position()
        assembly.buffer.position(start)
        assembly.buffer.write(bytes)
        bytes.position(position)
        for (piece in touching) {
            start = minOf(start, piece.first)
            end = maxOf(end, piece.last)
        }
        assembly.pieces.removeAll(touching)
        val at = assembly.pieces.indexOfFirst { it.first > start }
        assembly.pieces.add(if (at < 0) assembly.pieces.size else at, start..end)
    }

    private fun take(sequence: Int): ReassembledMessage? {
        val assembly = pending[sequence]?.takeIf { it.isComplete } ?: return null
        pending.remove(sequence)
        pendingBytes -= assembly.total
        assembly.buffer.position(0)
        assembly.buffer.setLimit(assembly.total)
        return ReassembledMessage(sequence, assembly.kind, assembly.buffer)
    }

    private fun discard(sequence: Int) {
        val assembly = pending.remove(sequence) ?: return
        pendingBytes -= assembly.total
        assembly.buffer.freeIfNeeded()
    }
}

package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.FailureGuard
import com.ditchoom.webrtc.dtls.LeakTrackingFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** No engine and no crypto here, so this runs on every target, Node included. */
class BoundedReassemblerTest {
    private val delivered = mutableListOf<Pair<Int, List<Int>>>()

    private fun bytes(values: List<Int>): ReadBuffer {
        val b = BufferFactory.managed().allocate(maxOf(values.size, 1).bytes, ByteOrder.BIG_ENDIAN)
        values.forEach { b.writeByte(it.toByte()) }
        b.resetForRead()
        b.setLimit(values.size)
        return b
    }

    private fun BoundedReassembler.take(
        sequence: Int,
        total: Int,
        offset: Int,
        values: List<Int>,
        kind: Int = 1,
    ) = offer(MessageFragment(sequence, kind, total, offset, bytes(values))) { message ->
        delivered += message.sequence to List(message.bytes.remaining()) { message.bytes.get(it).toInt() }
    }

    private fun reassembler(
        maxMessage: Int = 8,
        maxPending: Int = 16,
        pieces: Int = 64,
        order: DeliveryOrder = DeliveryOrder.InSequence(0),
    ) = BoundedReassembler(
        BufferFactory.managed(),
        ReassemblyLimits(maxMessageBytes = maxMessage, maxPendingBytes = maxPending, maxPendingMessages = 4, maxPiecesPerMessage = pieces),
        order,
    )

    @Test
    fun overlapping_and_repeated_pieces_make_one_message() {
        val r = reassembler()
        r.take(0, 5, 3, listOf(4, 5))
        r.take(0, 5, 0, listOf(1, 2))
        r.take(0, 5, 0, listOf(1, 2))
        r.take(0, 5, 1, listOf(2, 3, 4))
        assertEquals(listOf(0 to listOf(1, 2, 3, 4, 5)), delivered)
    }

    @Test
    fun a_message_over_the_limit_is_dropped() {
        val r = reassembler()
        r.take(0, 9, 0, listOf(1))
        r.take(0, 8, 0, List(8) { it })
        assertEquals(listOf(0 to List(8) { it }), delivered)
    }

    @Test
    fun a_full_budget_never_blocks_the_next_message_in_order() {
        val r = reassembler()
        for (ahead in 1..3) r.take(ahead, 8, 0, listOf(1)) // the budget holds two
        r.take(0, 8, 0, List(8) { 7 })
        assertEquals(listOf(0 to List(8) { 7 }), delivered)
    }

    @Test
    fun a_contradiction_starts_the_message_again() {
        val r = reassembler()
        r.take(0, 4, 0, listOf(9))
        r.take(0, 4, 0, listOf(1, 2, 3, 4)) // other bytes
        r.take(1, 6, 0, listOf(1, 1))
        r.take(1, 2, 0, listOf(5, 6)) // another length
        r.take(2, 2, 0, listOf(1), kind = 9)
        r.take(2, 2, 0, listOf(7, 8), kind = 1) // another kind
        assertEquals(listOf(0 to listOf(1, 2, 3, 4), 1 to listOf(5, 6), 2 to listOf(7, 8)), delivered)
    }

    @Test
    fun a_sequence_begins_where_it_is_told_to() {
        val r = reassembler(order = DeliveryOrder.InSequence(2))
        r.take(1, 1, 0, listOf(1))
        r.take(3, 1, 0, listOf(3))
        r.take(2, 1, 0, listOf(2))
        r.take(2, 1, 0, listOf(9))
        assertEquals(listOf(2 to listOf(2), 3 to listOf(3)), delivered)
    }

    /** Before anything is proven a number may come again with another content, and in any order. */
    @Test
    fun messages_are_handed_out_as_they_complete_when_asked_for() {
        val r = reassembler(order = DeliveryOrder.AsTheyComplete)
        r.take(1, 2, 1, listOf(2))
        r.take(0, 1, 0, listOf(5))
        r.take(1, 2, 0, listOf(1))
        r.take(0, 1, 0, listOf(6))
        r.take(4, 1, 0, listOf(7)) // too far ahead
        assertEquals(listOf(0 to listOf(5), 1 to listOf(1, 2), 0 to listOf(6)), delivered)
    }

    @Test
    fun what_is_closed_while_it_delivers_delivers_nothing_more() {
        val r = reassembler()
        r.take(1, 1, 0, listOf(66))
        r.offer(MessageFragment(0, 1, 1, 0, bytes(listOf(1)))) { message ->
            delivered += message.sequence to emptyList()
            r.close()
        }
        assertEquals(listOf(0 to emptyList()), delivered)
    }

    @Test
    fun the_number_of_loose_pieces_is_bounded() {
        val r = reassembler(pieces = 2)
        r.take(0, 8, 0, listOf(0))
        r.take(0, 8, 2, listOf(2))
        r.take(0, 8, 4, listOf(4)) // a third loose piece is dropped
        r.take(0, 8, 0, List(4) { it })
        r.take(0, 8, 5, listOf(5, 6, 7))
        assertEquals(emptyList(), delivered)
        r.take(0, 8, 4, listOf(4))
        assertEquals(listOf(0 to List(8) { it }), delivered)
    }

    @Test
    fun every_buffer_comes_back() {
        val memory = LeakTrackingFactory()
        val r = BoundedReassembler(memory, ReassemblyLimits(maxMessageBytes = 8, maxPendingBytes = 16))
        for (sequence in 1..5) r.take(sequence, 8, 0, listOf(1))
        r.take(1, 7, 0, listOf(1)) // contradiction
        r.close()
        memory.assertNoLeaks("an abandoned reassembly")
    }

    @Test
    fun the_failure_guard_turns_a_throwable_into_a_value_and_lets_cancellation_pass() {
        val guard = FailureGuard { it.message.orEmpty() }
        assertEquals("ok", guard.run(onFailure = { "failed: $it" }) { "ok" })
        assertEquals("failed: broken", guard.run(onFailure = { "failed: $it" }) { error("broken") })
        assertFailsWith<CancellationException> { guard.run(onFailure = { "" }) { throw CancellationException("stop") } }
    }
}

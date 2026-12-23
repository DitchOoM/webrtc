@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.LeakTrackingFactory
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * A buffer factory that has nothing to give, once, at every allocation there is in a session: messages of several fragments both ways, lost
 * and out of order, and a path that gets narrower under them. Whichever it is, no memory is lost, no message arrives in part or twice, and
 * what is sent afterwards arrives.
 */
class RefusedAllocationTest {
    private class NoMemory : Exception("no memory")

    /** Fails at allocation number [at], counted from 1; 0 never does. */
    private class Refusing(
        private val at: Int,
    ) : BufferFactory by BufferFactory.Default {
        val memory = LeakTrackingFactory()
        var asked = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            if (++asked == at) throw NoMemory()
            return memory.allocate(size, byteOrder)
        }
    }

    private class Side(
        val association: SctpAssociation,
    ) {
        /** Datagrams on their way to it. */
        val coming = ArrayDeque<ByteArray>()
        val heard = ArrayList<String>()
        val accepted = ArrayList<String>()
    }

    private class Session(
        refusesAt: Int,
    ) {
        val factory = Refusing(refusesAt)
        val a = Side(SctpAssociation(SctpConfig(bufferFactory = factory), Random(1), errorDetection = TransportErrorDetection.CrcOnly))
        val b = Side(SctpAssociation(SctpConfig(), Random(2), errorDetection = TransportErrorDetection.CrcOnly))
        var now = Instant.fromEpochSeconds(0)
        var refused = 0

        /** Which of the datagrams sent from now on are lost, by their number. */
        var loses: (Int) -> Boolean = { false }
        private var sent = 0

        fun losing(which: (Int) -> Boolean) {
            sent = 0
            loses = which
        }

        fun post(
            to: Side,
            event: SctpEvent,
        ): Boolean {
            val outputs =
                try {
                    to.association.handle(event, now)
                } catch (_: NoMemory) {
                    refused++
                    return false
                }
            val receipts = ArrayList<DeliveryReceipt>()
            for (output in outputs) {
                when (output) {
                    is SctpOutput.Transmit -> {
                        output.packet.position(0)
                        val bytes = output.packet.readByteArray(output.packet.remaining()).copyOf()
                        output.packet.freeIfNeeded()
                        if (!loses(sent++)) (if (to === a) b else a).coming.addLast(bytes)
                    }
                    is SctpOutput.ReclaimRetained -> output.packet.freeIfNeeded()
                    is SctpOutput.MessageReceived -> {
                        to.heard += text(output.payload)
                        output.payload.freeIfNeeded()
                        receipts += output.receipt
                    }
                    else -> Unit
                }
            }
            for (receipt in receipts) post(to, SctpEvent.MessageConsumed(receipt))
            return true
        }

        fun send(
            from: Side,
            message: String,
            order: DeliveryOrder = DeliveryOrder.Ordered,
        ) {
            val payload = buffer(message)
            val options =
                SctpSendOptions(
                    StreamId(
                        if (order ==
                            DeliveryOrder.Ordered
                        ) {
                            0
                        } else {
                            2
                        },
                    ),
                    PayloadProtocolId.WebRtcBinary,
                    delivery = order,
                )
            if (post(from, SctpEvent.SendMessage(options, payload))) from.accepted += message
        }

        /** Hands over everything that is on its way, in [order], and what that brings about. */
        fun deliver(order: (List<ByteArray>) -> List<ByteArray> = { it }) {
            while (a.coming.isNotEmpty() || b.coming.isNotEmpty()) {
                for (side in listOf(a, b)) {
                    val batch = order(side.coming.toList())
                    side.coming.clear()
                    for (datagram in batch) post(side, SctpEvent.DatagramReceived(BufferFactory.Default.wrap(datagram)))
                }
            }
        }

        /** Until nothing is on its way and no timer runs, or [millis] have passed. */
        fun settle(millis: Long) {
            val end = now + millis.milliseconds
            while (true) {
                deliver()
                val due = listOfNotNull(a.association.nextDeadline(now), b.association.nextDeadline(now)).minOrNull() ?: return
                if (due > end) {
                    now = end
                    return
                }
                if (due > now) now = due
                for (side in listOf(a, b)) {
                    if (side.association.nextDeadline(now)?.let { it <= now } == true) post(side, SctpEvent.TimerFired)
                }
            }
        }

        private fun buffer(text: String): ReadBuffer {
            val buffer = BufferFactory.Default.allocate(text.length.bytes, ByteOrder.BIG_ENDIAN)
            for (c in text) buffer.writeByte(c.code.toByte())
            buffer.resetForRead()
            return buffer
        }

        private fun text(payload: ReadBuffer): String =
            buildString { for (i in payload.position() until payload.limit()) append((payload.get(i).toInt() and 0xFF).toChar()) }
    }

    private fun message(
        name: Char,
        bytes: Int,
    ) = name.toString().repeat(bytes)

    private fun run(refusesAt: Int): Session {
        val s = Session(refusesAt)
        s.post(s.a, SctpEvent.Associate)
        s.settle(10_000)
        // The first attempt to associate may be the one that failed.
        if (s.a.association.state == SctpAssociationState.Closed) s.post(s.a, SctpEvent.Associate)
        s.settle(20_000)
        assertEquals(SctpAssociationState.Established, s.a.association.state, "allocation $refusesAt")

        s.send(s.a, message('a', 4_000))
        s.send(s.b, message('b', 4_000))
        s.settle(1_000)

        // To a: a message without its middle, two that are whole behind it, and then the middle, which completes all of them.
        s.losing { it == 1 }
        s.send(s.b, message('c', 3_000))
        s.send(s.b, message('d', 2_500))
        s.send(s.b, message('e', 2_500), DeliveryOrder.Unordered)
        s.deliver { it.reversed() }
        s.losing { false }
        s.settle(5_000)

        // From a: more than the window takes, and the path gets narrower when some of it is out and lost.
        s.losing { it % 2 == 0 }
        for (name in 'f'..'l') s.send(s.a, message(name, 3_000))
        s.post(s.a, SctpEvent.PacketLimit(SctpPacketLimit.Bytes(700)))
        s.deliver()
        s.losing { false }
        s.post(s.a, SctpEvent.PacketLimit(SctpPacketLimit.Bytes(700)))
        s.settle(60_000)

        // Whatever failed, both directions go on.
        s.send(s.a, message('y', 2_000))
        s.send(s.b, message('z', 2_000))
        s.settle(60_000)
        return s
    }

    @Test
    fun withoutAFailureEverythingArrives() {
        val all = run(refusesAt = 0)
        assertEquals(0, all.refused)
        assertEquals(9, all.a.accepted.size)
        assertEquals(5, all.b.accepted.size)
        all.check(0)
        assertTrue(all.factory.asked > 50, "${all.factory.asked}")
    }

    // Together these are every allocation there is. Each is a session of its own, and a test runner in JavaScript gives a test two seconds.

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_1() = everyOne(from = 1)

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_2() = everyOne(from = 2)

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_3() = everyOne(from = 3)

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_4() = everyOne(from = 4)

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_5() = everyOne(from = 5)

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_6() = everyOne(from = 6)

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_7() = everyOne(from = 7)

    @Test
    fun anAllocationFailsAndNothingIsLostOrHalf_8() = everyOne(from = 8)

    /** Every [PARTS]th allocation, beginning with number [from]. */
    private fun everyOne(from: Int) {
        val last = run(refusesAt = 0).factory.asked
        for (n in from..last step PARTS) {
            val s = run(n)
            assertEquals(1, s.refused, "allocation $n")
            s.check(n)
        }
    }

    private fun Session.check(n: Int) {
        assertEquals(names(a.accepted), names(b.heard), "allocation $n: from a")
        // What is not ordered may come in another place, but once.
        assertEquals(names(b.accepted).sorted(), names(a.heard).sorted(), "allocation $n: to a")
        assertEquals(names(b.accepted) - "e2500", names(a.heard) - "e2500", "allocation $n: to a, in order")
        for (output in a.association.close()) if (output is SctpOutput.ReclaimRetained) output.packet.freeIfNeeded()
        factory.memory.assertNoLeaks("a, whose allocation $n failed,")
        factory.memory.assertPoolDrained("a, whose allocation $n failed,")
        factory.memory.free()
    }

    /** Short enough to read: the letter and how many there are; anything else in it shows. */
    private fun names(messages: List<String>): List<String> = messages.map { m -> m.toSet().joinToString("") + m.length }

    private companion object {
        const val PARTS = 8
    }
}

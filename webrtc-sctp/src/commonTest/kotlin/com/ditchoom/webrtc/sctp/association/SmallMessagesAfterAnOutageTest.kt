@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.SctpDecodeResult
import com.ditchoom.webrtc.sctp.SctpPacket
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.Tsn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Ten small messages a second go on through an outage, and hundreds wait when the path is back. One packet for each was a burst that a socket's
 * memory does not hold: what it dropped came with the timer, 3, 6, 12 and 24 seconds later, although the path was good.
 */
class SmallMessagesAfterAnOutageTest {
    private val sim =
        SctpSim().also {
            it.associateA()
            it.run()
        }
    private val a = sim.a
    private var now: Instant = sim.now

    private fun sent(event: SctpEvent): List<List<Tsn>> =
        a
            .handle(event, now)
            .filterIsInstance<SctpOutput.Transmit>()
            .map {
                it.packet.position(0)
                val bytes = it.packet.remaining()
                val chunks = assertIs<SctpDecodeResult.Success>(SctpPacket.decode(it.packet.slice())).packet.chunks
                chunks.filterIsInstance<SctpChunk.Data>().map { it.tsn }.also { numbers ->
                    if (numbers.isNotEmpty()) assertTrue(bytes <= LARGEST, "$bytes bytes")
                }
            }.filter { it.isNotEmpty() }

    private fun say(times: Int): List<Tsn> =
        (1..times).flatMap {
            sent(SctpEvent.SendMessage(SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary), payload(20))).flatten()
        }

    @Test
    fun whatIsLostGoesInFullPackets() {
        val all = say(60)
        assertEquals(60, all.size)
        now = checkNotNull(a.nextDeadline(now))
        val packets = sent(SctpEvent.TimerFired)
        assertEquals(all, packets.flatten())
        // 1216 bytes for chunks in a packet of 1228, and 36 for each.
        assertEquals(listOf(33, 27), packets.map { it.size })
    }

    /** The window is that of a new path, four packets of user bytes. */
    @Test
    fun whatWaitedGoesInFullPackets() {
        fun path(number: UInt) =
            SctpEvent.PathChanged(SctpPathProfile.Assessed(PathIdentity(number), PathAddressFamily.Ipv4, PathOverheadBytes(65)))
        sent(path(1u))
        val first = say(700)
        repeat(3) {
            now = checkNotNull(a.nextDeadline(now))
            sent(SctpEvent.TimerFired)
        }
        now += 1.seconds
        val packets = sent(path(2u))
        assertTrue(first.size < 700, "the rest has waited")
        assertTrue(packets.size <= 10, "${packets.size} packets for ${packets.sumOf { it.size }} messages")
        assertTrue(packets.dropLast(1).all { it.size == 33 }, "${packets.map { it.size }}")
    }

    /** A message alone is the packet that was kept, and costs no other one. */
    @Test
    fun oneMessageIsThePacketThatIsKept() {
        val out = a.handle(SctpEvent.SendMessage(SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary), payload(20)), now)
        assertIs<SctpOutput.Transmit.Retained>(out.filterIsInstance<SctpOutput.Transmit>().single())
        now = checkNotNull(a.nextDeadline(now))
        assertIs<SctpOutput.Transmit.Retained>(a.handle(SctpEvent.TimerFired, now).filterIsInstance<SctpOutput.Transmit>().single())
    }

    private companion object {
        const val LARGEST = 1_228
    }
}

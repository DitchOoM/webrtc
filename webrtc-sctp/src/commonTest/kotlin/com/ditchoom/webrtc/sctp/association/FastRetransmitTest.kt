@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.webrtc.sctp.GapAckBlock
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.SctpDecodeResult
import com.ditchoom.webrtc.sctp.SctpPacket
import com.ditchoom.webrtc.sctp.SctpPacketBuilder
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.Tsn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/** RFC 9260 section 7.2.4: what counts as a report of a missing chunk, and that a chunk is repeated for such reports once. */
class FastRetransmitTest {
    private val sim =
        SctpSim().also {
            it.associateA()
            it.run()
        }
    private val a = sim.a
    private var now = sim.now
    private val options = SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary)

    private fun sent(event: SctpEvent): List<Tsn> =
        a
            .handle(event, now)
            .filterIsInstance<SctpOutput.Transmit>()
            .flatMap {
                it.packet.position(0)
                assertIs<SctpDecodeResult.Success>(SctpPacket.decode(it.packet.slice())).packet.chunks
            }.filterIsInstance<SctpChunk.Data>()
            .map { it.tsn }

    /** Everything up to [last] has arrived. */
    private fun upTo(last: Tsn): List<Tsn> {
        val sack = SctpChunk.Sack(last, 100_000u, emptyList(), emptyList())
        return sent(SctpEvent.DatagramReceived(SctpPacketBuilder(5000u, 5000u, a.localVerificationTag).add(sack).encode()))
    }

    private fun send(count: Int): List<Tsn> = (1..count).flatMap { sent(SctpEvent.SendMessage(options, payload(12))) }

    /** Everything before [missing] has arrived, and what follows it up to [last]. */
    private fun without(
        missing: Tsn,
        last: Tsn,
    ): List<Tsn> {
        val before = Tsn(missing.value - 1u)
        val gap = GapAckBlock(2u.toUShort(), (last.value - before.value).toUShort())
        val sack = SctpChunk.Sack(before, 100_000u, listOf(gap), emptyList())
        return sent(SctpEvent.DatagramReceived(SctpPacketBuilder(5000u, 5000u, a.localVerificationTag).add(sack).encode()))
    }

    @Test
    fun threeReportsRepeatTheChunk() {
        val all = send(5)
        assertEquals(emptyList(), without(all[0], all[1]))
        assertEquals(emptyList(), without(all[0], all[2]))
        assertEquals(listOf(all[0]), without(all[0], all[3]))
    }

    @Test
    fun anAcknowledgementOfNothingNewIsNoReport() {
        val all = send(5)
        repeat(20) { assertEquals(emptyList(), without(all[0], all[1])) }
        assertEquals(emptyList(), without(all[0], all[2]))
        assertEquals(listOf(all[0]), without(all[0], all[3]))
    }

    @Test
    fun aChunkIsRepeatedForReportsOnceAndThenByTheTimer() {
        val all = send(20)
        val repeated = (1..18).flatMap { without(all[0], all[it]) }
        assertEquals(listOf(all[0]), repeated)
        now = checkNotNull(a.nextDeadline(now))
        assertEquals(all[0], sent(SctpEvent.TimerFired).first())
    }

    @Test
    fun theFirstRepeatDoesNotWaitForTheWindowAndStartsTheTimerAnew() {
        // More than the window takes, so what is in flight fills it, and half of it is still over the window that is left after the cut.
        val all = (1..40).flatMap { sent(SctpEvent.SendMessage(options, payload(1_000))) }
        assertTrue(all.size > 3, "$all")
        now += 500.milliseconds
        val before = a.congestionWindowBytes
        without(all[0], all[1])
        without(all[0], all[2])
        assertEquals(all[0], without(all[0], all[3]).first())
        assertTrue(a.congestionWindowBytes <= before, "$before, then ${a.congestionWindowBytes}")
        assertTrue(checkNotNull(a.nextDeadline(now)) - now >= 1.seconds, "RTO.Min at least from the repeat on")
    }

    @Test
    fun whileRecoveringASackThatMovesOnReportsEverythingItDoesNotHave() {
        val all = send(12)
        // Numbers 0 and 5 are missing. The three reports for 0 begin a recovery; 5 has none yet that is newly acknowledged after it.
        for (last in 1..3) without(all[0], all[last])
        assertEquals(emptyList(), gapAt(all, first = 0, second = 5, last = 7), "0 has been repeated, 5 is reported once")
        // The repeat of 0 has arrived, and the SACKs that follow move on by one chunk each.
        assertEquals(emptyList(), without(all[5], all[7]))
        val more = send(1)
        assertEquals(listOf(all[5]), without(all[5], more[0]))
    }

    private fun gapAt(
        all: List<Tsn>,
        first: Int,
        second: Int,
        last: Int,
    ): List<Tsn> {
        val before = Tsn(all[first].value - 1u)

        fun offset(index: Int) = (all[index].value - before.value).toUShort()
        val gaps = listOf(GapAckBlock(offset(first + 1), offset(second - 1)), GapAckBlock(offset(second + 1), offset(last)))
        val sack = SctpChunk.Sack(before, 100_000u, gaps, emptyList())
        return sent(SctpEvent.DatagramReceived(SctpPacketBuilder(5000u, 5000u, a.localVerificationTag).add(sack).encode()))
    }

    @Test
    fun theWindowIsCutOncePerFlightAndDoesNotGrowMeanwhile() {
        val control = CongestionControl(SctpConfig(), 1_000_000u)
        repeat(20) { control.onDataAcked(100_000, fullyUtilized = true) }
        val grown = control.cwnd
        control.onFastRetransmit(upTo = Tsn(100u))
        assertEquals(grown / 2, control.cwnd)
        control.onFastRetransmit(upTo = Tsn(120u))
        control.onDataAcked(100_000, fullyUtilized = true)
        control.onCumulativeAck(Tsn(99u))
        control.onDataAcked(100_000, fullyUtilized = true)
        assertEquals(grown / 2, control.cwnd)
        assertTrue(control.isRecovering)

        control.onCumulativeAck(Tsn(100u))
        assertTrue(!control.isRecovering, "everything that was out then has arrived")
        control.onDataAcked(100_000, fullyUtilized = true)
        assertTrue(control.cwnd > grown / 2)
        val before = control.cwnd
        control.onFastRetransmit(upTo = Tsn(200u))
        assertEquals(before / 2, control.cwnd)
    }

    @Test
    fun theWindowGrowsAgainOnceTheRepairedFlightHasArrived() {
        val all = (1..40).flatMap { sent(SctpEvent.SendMessage(options, payload(1_000))) }
        val afterwards = (1..3).flatMap { without(all[0], all[it]) }
        val cut = a.congestionWindowBytes
        var highest = (all + afterwards).reduce { x, y -> if (x.sackPrecedes(y)) y else x }
        repeat(6) { highest = upTo(highest).lastOrNull() ?: highest }
        assertTrue(a.congestionWindowBytes > cut, "$cut, then ${a.congestionWindowBytes}")
    }

    @Test
    fun theTimerEndsARecoverySoThatTheWindowGrowsAgain() {
        val control = CongestionControl(SctpConfig(), 1_000_000u)
        control.onFastRetransmit(upTo = Tsn(100u))
        control.onTimeout()
        val least = control.cwnd
        control.onDataAcked(100_000, fullyUtilized = true)
        assertTrue(control.cwnd > least)
    }

    @Test
    fun afterASilenceEachChunkGoesAFewTimesAndNotHundreds() {
        val sim = SctpSim(impairment = Impairment(delay = 30.milliseconds, jitter = 20.milliseconds))
        sim.associateA()
        sim.run()
        var datagrams = 0
        var down = true
        sim.dropFilter = {
            if (!down) datagrams++
            down
        }
        val start = sim.now
        repeat(MESSAGES) {
            sim.post(toA = true, SctpEvent.SendMessage(options, payload(12)))
            sim.post(toA = false, SctpEvent.SendMessage(options, payload(12)))
            sim.runUntil(start + 100.milliseconds * (it + 1))
        }
        down = false
        sim.runUntil(sim.now + 60.seconds)
        assertEquals(MESSAGES, sim.inboxA.size)
        assertEquals(MESSAGES, sim.inboxB.size)
        assertTrue(datagrams <= MESSAGES * 2 * 4, "$datagrams datagrams for $MESSAGES messages each way")
    }

    private companion object {
        const val MESSAGES = 300
    }
}

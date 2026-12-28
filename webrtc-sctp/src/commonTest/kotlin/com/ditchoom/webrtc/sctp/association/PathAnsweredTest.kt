@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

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
import kotlin.time.Instant

/** A check below has been answered. It means something to SCTP when its own timer has run out meanwhile, and then once. */
class PathAnsweredTest {
    private val sim =
        SctpSim().also {
            it.associateA()
            it.run()
        }
    private val a = sim.a
    private var now: Instant = sim.now
    private val answered = SctpEvent.PathAnswered(50.milliseconds)

    private fun sent(event: SctpEvent): List<List<SctpChunk>> =
        a.handle(event, now).filterIsInstance<SctpOutput.Transmit>().map {
            it.packet.position(0)
            assertIs<SctpDecodeResult.Success>(SctpPacket.decode(it.packet.slice())).packet.chunks
        }

    private fun say() = sent(SctpEvent.SendMessage(SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary), payload(100)))

    private fun numbers(packets: List<List<SctpChunk>>): List<Tsn> = packets.flatten().map { assertIs<SctpChunk.Data>(it).tsn }

    private fun timeOut(times: Int) =
        repeat(times) {
            now = checkNotNull(a.nextDeadline(now))
            sent(SctpEvent.TimerFired)
        }

    @Test
    fun theOldestChunkGoesAloneAndTheTimerStartsAnew() {
        val all = numbers((1..40).flatMap { say() })
        timeOut(4)
        assertEquals(16.seconds, checkNotNull(a.nextDeadline(now)) - now, "a second, doubled four times")
        now += 5.seconds
        val window = a.congestionWindowBytes
        assertEquals(listOf(all.first()), numbers(sent(answered)))
        assertEquals(1.seconds, checkNotNull(a.nextDeadline(now)) - now, "RTO.Min: the path took 50 ms")
        assertEquals(window, a.congestionWindowBytes)
    }

    @Test
    fun onlyOnceUntilThePeerAcknowledgesSomething() {
        val first = say()
        timeOut(2)
        assertEquals(1, sent(answered).size)
        assertEquals(emptyList(), sent(answered))
        timeOut(1)
        assertEquals(emptyList(), sent(answered))
        val number = numbers(first).single()
        a.handle(SctpEvent.DatagramReceived(sackOf(number)), now)
        assertEquals(null, a.nextDeadline(now)?.takeIf { a.bufferedBytes > 0 })
        say()
        timeOut(1)
        assertEquals(1, sent(answered).size)
    }

    private fun sackOf(number: Tsn) =
        SctpPacketBuilder(5000u, 5000u, a.localVerificationTag)
            .add(SctpChunk.Sack(number, 100_000u, emptyList(), emptyList()))
            .encode()

    @Test
    fun aPathThatWasNeverSilentChangesNothing() {
        assertEquals(emptyList(), sent(answered))
        say()
        val deadline = a.nextDeadline(now)
        assertEquals(emptyList(), sent(answered))
        assertEquals(deadline, a.nextDeadline(now))
    }

    private fun path(number: UInt) =
        SctpEvent.PathChanged(SctpPathProfile.Assessed(PathIdentity(number), PathAddressFamily.Ipv4, PathOverheadBytes(65)))

    /** The last try went into the path that is gone. Waiting for a timer of the new path kept a connection silent a second longer than its outage. */
    @Test
    fun whatTimedOutOnThePathBeforeGoesOnTheNewOneAtOnce() {
        sent(path(1u))
        val all = numbers((1..3).flatMap { say() })
        timeOut(3)
        now += 100.milliseconds
        assertEquals(all, numbers(sent(path(2u))))
        assertEquals(1.seconds, checkNotNull(a.nextDeadline(now)) - now)
        assertEquals(emptyList(), sent(path(2u)), "the same path again is no news")
    }

    /** A window of a new path goes at once (RFC 8261 section 6.1) and not all that was lost, and a path that changes again has nothing sent twice. */
    @Test
    fun noMoreThanTheWindowOfANewPathGoesAtOnce() {
        sent(path(1u))
        repeat(400) { say() }
        val first = a.congestionWindowBytes
        timeOut(2)
        val again = numbers(sent(path(2u)))
        assertTrue(again.size * 100 in 1..first, "${again.size} of 100 bytes in a window of $first")
        assertEquals(emptyList(), sent(path(3u)))
        assertEquals(emptyList(), sent(path(2u)))
    }

    /** What is on its way over a path that worked arrives, as a rule. */
    @Test
    fun whatHasNotTimedOutIsNotSentTwice() {
        sent(path(1u))
        repeat(3) { say() }
        now += 100.milliseconds
        assertEquals(emptyList(), sent(path(2u)))
    }

    @Test
    fun aMessageThatMayGoOnceIsNotTheOneThatGoes() {
        val once = SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary, reliability = Reliability.MaxRetransmits(0))
        sent(SctpEvent.SendMessage(once, payload(100)))
        val next = numbers(say()).single()
        timeOut(2)
        val data = sent(answered).flatten().filterIsInstance<SctpChunk.Data>()
        assertEquals(listOf(next), data.map { it.tsn })
    }
}

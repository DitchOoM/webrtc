@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.SctpDecodeResult
import com.ditchoom.webrtc.sctp.SctpPacket
import com.ditchoom.webrtc.sctp.SctpPacketBuilder
import com.ditchoom.webrtc.sctp.StreamId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What the end of an association sends and when, packet by packet, with a clock the test turns. */
class ShutdownRulesTest {
    private val sim =
        SctpSim().also {
            it.associateA()
            it.run()
        }
    private var now: Instant = sim.now

    internal class Sent(
        val bytes: ReadBuffer,
        val chunks: List<SctpChunk>,
    ) {
        val names = chunks.map { it::class.simpleName }
    }

    private fun SctpAssociation.on(event: SctpEvent): List<Sent> =
        handle(event, now).filterIsInstance<SctpOutput.Transmit>().map {
            it.packet.position(0)
            Sent(it.packet.slice(), assertIs<SctpDecodeResult.Success>(SctpPacket.decode(it.packet.slice())).packet.chunks)
        }

    private fun SctpAssociation.hears(sent: Sent) = on(SctpEvent.DatagramReceived(sent.bytes.also { it.position(0) }.slice()))

    private fun say(
        size: Int,
        reliability: Reliability = Reliability.Reliable,
    ) = SctpEvent.SendMessage(SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary, reliability = reliability), payload(size))

    /** The queue is longer than the window: only its very last chunk asks for an acknowledgement at once. */
    @Test
    fun theLastWaitingChunkAsksForItsAcknowledgement() {
        val all = sim.a.congestionWindowBytes / sim.a.fragmentCeiling + 2
        val first = sim.a.on(say(all * sim.a.fragmentCeiling))
        assertEquals(all - 2, first.data().size)
        assertEquals(emptyList(), sim.a.on(SctpEvent.Shutdown))
        val answers = first.flatMap { sim.b.hears(it) }
        val rest = answers.flatMap { sim.a.hears(it) }.data()
        assertEquals(listOf(false, true), rest.map { it.flags.immediate })
    }

    /** An answer to a chunk that went twice does not say which of the two it is for (Karn's algorithm), so it measures nothing. */
    @Test
    fun aRepeatedChunkMeasuresNoRoundTrip() {
        fun armedAfter(closing: Boolean): Duration {
            val sim =
                SctpSim().also {
                    it.associateA()
                    it.run()
                }
            now = sim.now
            var data = sim.a.on(say(10)).single()
            now += 2_500.milliseconds
            if (closing) data = sim.a.on(SctpEvent.Shutdown).single()
            now += 100.milliseconds
            val sack =
                sim.b
                    .hears(data)
                    .ifEmpty {
                        now += 200.milliseconds
                        sim.b.on(SctpEvent.TimerFired)
                    }.single()
            val shutdown = sim.a.hears(sack) + if (closing) emptyList() else sim.a.on(SctpEvent.Shutdown)
            assertEquals(listOf("Shutdown"), shutdown.single().names)
            return sim.a.nextDeadline(now)!! - now
        }
        assertEquals(3.seconds, armedAfter(closing = true), "RTO.Initial: nothing was measured")
        assertEquals(8_400.milliseconds, armedAfter(closing = false), "three times the 2.8 seconds it took")
    }

    /** The peer's data shows that it lives, so the SHUTDOWN that goes with its acknowledgement has the whole time to be answered. */
    @Test
    fun aShutdownThatGoesAgainWithASackHasItsWholeTimeAgain() {
        assertEquals(
            listOf("Shutdown"),
            sim.a
                .on(SctpEvent.Shutdown)
                .single()
                .names,
        )
        assertEquals(3.seconds, sim.a.nextDeadline(now)!! - now)
        now += 900.milliseconds
        assertEquals(
            listOf("Sack", "Shutdown"),
            sim.a
                .hears(sim.b.on(say(10)).single())
                .single()
                .names,
        )
        assertEquals(3.seconds, sim.a.nextDeadline(now)!! - now)
    }

    /** RFC 9260 section 9.2, T5-shutdown-guard: five times RTO.Max, whatever the peer still sends. */
    @Test
    fun aPeerThatGoesOnSendingIsLeftAfterFiveMinutes() {
        val began = now
        sim.a.on(SctpEvent.Shutdown)
        while (true) {
            now += 500.milliseconds
            if (now - began >= 300.seconds) break
            val answer = sim.a.hears(sim.b.on(say(10)).last()).single()
            assertEquals(listOf("Sack", "Shutdown"), answer.names)
            sim.b.hears(sackOnly(answer))
        }
        assertEquals(began + 300.seconds, sim.a.nextDeadline(now - 1.milliseconds))
        val end = sim.a.handle(SctpEvent.TimerFired, now)
        assertEquals(SctpFailureReason.ShutdownTimeout, end.filterIsInstance<SctpOutput.Aborted>().single().reason)
        assertEquals(1, end.filterIsInstance<SctpOutput.Transmit>().size, "an ABORT")
        assertEquals(SctpAssociationState.Closed, sim.a.state)
    }

    /** A packet of [like]'s sender with [chunks]. */
    private fun packet(
        like: Sent,
        chunks: List<SctpChunk>,
    ): Sent {
        val header = assertIs<SctpDecodeResult.Success>(SctpPacket.decode(like.bytes.also { it.position(0) }.slice())).packet
        val builder = SctpPacketBuilder(header.sourcePort, header.destinationPort, header.verificationTag)
        for (chunk in chunks) builder.add(chunk)
        return Sent(builder.encode(), chunks)
    }

    /** The acknowledgement of [answer] without its SHUTDOWN, as a peer that takes no notice of that hears it. */
    private fun sackOnly(answer: Sent) = packet(answer, answer.chunks.filterIsInstance<SctpChunk.Sack>())

    @Test
    fun aMessageThatMayGoOnceGoesOnce() {
        for ((most, sends) in listOf(0 to 1, 1 to 2, 2 to 3)) {
            val sim =
                SctpSim().also {
                    it.associateA()
                    it.run()
                }
            now = sim.now
            var count =
                sim.a
                    .on(say(10, Reliability.MaxRetransmits(most)))
                    .data()
                    .size
            count +=
                sim.a
                    .on(SctpEvent.Shutdown)
                    .data()
                    .size
            assertEquals(minOf(2, sends), count, "$most repeats are allowed, and closing is one")
            repeat(10) {
                now = sim.a.nextDeadline(now) ?: return@repeat
                count +=
                    sim.a
                        .on(SctpEvent.TimerFired)
                        .data()
                        .size
            }
            assertEquals(sends, count, "$most repeats are allowed")
        }
    }

    @Test
    fun aMessageWhoseTimeIsOverIsNotRepeated() {
        sim.a.on(say(10, Reliability.MaxLifetime(100.milliseconds)))
        now += 101.milliseconds
        assertEquals(emptyList(), sim.a.on(SctpEvent.Shutdown))
    }

    /** Full packets that go before the acknowledgement leave it as it is, with the chunks that came twice. */
    @Test
    fun aSackThatDoesNotFitKeepsItsDuplicates() {
        val data = sim.a.on(say(10)).single()
        val tsn = listOf(data).data().single().tsn
        assertEquals(emptyList(), sim.b.hears(data), "it waits for its delay")
        val full = sim.b.on(say(sim.b.congestionWindowBytes / sim.b.fragmentCeiling * sim.b.fragmentCeiling * 2))
        val sack =
            full
                .drop(1)
                .flatMap { sim.a.hears(it) }
                .last { "Sack" in it.names }
                .chunks
                .filterIsInstance<SctpChunk.Sack>()
        val answers = sim.b.hears(packet(data, data.chunks + sack))
        assertTrue(answers.data().isNotEmpty(), "the window is open again")
        val sacks = answers.flatMap { it.chunks }.filterIsInstance<SctpChunk.Sack>()
        assertEquals(listOf(listOf(tsn)), sacks.map { it.duplicateTsns })
    }
}

private fun List<ShutdownRulesTest.Sent>.data() = flatMap { it.chunks }.filterIsInstance<SctpChunk.Data>()

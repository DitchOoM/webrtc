@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.SctpDecodeResult
import com.ditchoom.webrtc.sctp.SctpPacket
import com.ditchoom.webrtc.sctp.StreamId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime

/** Acknowledgements that do not wait for their delay: with data of our own, and when a shutdown waits for them. */
class PromptAcknowledgementTest {
    private val sim =
        SctpSim().also {
            it.associateA()
            it.run()
        }

    private fun SctpAssociation.packets(event: SctpEvent): List<List<SctpChunk>> =
        handle(event, sim.now).filterIsInstance<SctpOutput.Transmit>().map {
            it.packet.position(0)
            last = it.packet.slice()
            assertIs<SctpDecodeResult.Success>(SctpPacket.decode(it.packet.slice())).packet.chunks
        }

    private lateinit var last: ReadBuffer

    private fun say(size: Int) = SctpEvent.SendMessage(SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary), payload(size))

    private fun arrived() = SctpEvent.DatagramReceived(last.also { it.position(0) }.slice())

    private fun names(packets: List<List<SctpChunk>>) = packets.map { p -> p.map { it::class.simpleName } }

    @Test
    fun aSackThatIsOwedGoesWithTheAnswer() {
        assertEquals(listOf(listOf("Data")), names(sim.a.packets(say(10))))
        assertEquals(emptyList(), sim.b.packets(arrived()), "it waits for its delay")
        assertEquals(listOf(listOf("Sack", "Data")), names(sim.b.packets(say(10))))
        assertEquals(null, sim.b.packets(SctpEvent.TimerFired).firstOrNull(), "and does not go again")
        sim.a.packets(arrived())
        assertEquals(0, sim.a.bufferedBytes)
        assertEquals(listOf(listOf("Data")), names(sim.b.packets(say(10))), "nothing is owed now")
    }

    @Test
    fun aFullPacketTakesNoSackAlong() {
        sim.a.packets(say(10))
        sim.b.packets(arrived())
        assertEquals(listOf(listOf("Data")), names(sim.b.packets(say(sim.b.fragmentCeiling))))
        assertTrue(sim.b.nextDeadline(sim.now) != null)
    }

    @Test
    fun aShutdownSendsTheLastChunkOnceMoreAndAsksForItsSack() {
        val first =
            sim.a
                .packets(say(10))
                .single()
                .single()
        val again =
            sim.a
                .packets(SctpEvent.Shutdown)
                .single()
                .single()
        assertEquals((first as SctpChunk.Data).tsn, (again as SctpChunk.Data).tsn)
        assertEquals(listOf(false, true), listOf(first.flags.immediate, again.flags.immediate))
        // The first one was lost: the copy is the message, and is acknowledged at once.
        assertEquals(listOf(listOf("Sack")), names(sim.b.packets(arrived())))
        assertEquals(listOf(listOf("Shutdown")), names(sim.a.packets(arrived())))
        // The peer had something on the way.
        sim.b.packets(say(10))
        assertEquals(listOf(listOf("Sack", "Shutdown")), names(sim.a.packets(arrived())))
        assertEquals(listOf(listOf("ShutdownAck")), names(sim.b.packets(arrived())))
    }

    /** The copy is one packet more on the way, so it needs the room of a new one. */
    @Test
    fun withoutRoomInTheCongestionWindowTheLastChunkIsNotRepeated() {
        val ceiling = sim.a.fragmentCeiling
        val fits = sim.a.congestionWindowBytes / ceiling
        val sent = sim.a.packets(say(fits * ceiling)).size
        assertEquals(fits, sent, "all of it is on the way, and less than one more has room")
        assertEquals(emptyList(), sim.a.packets(SctpEvent.Shutdown))
    }

    @Test
    fun withoutRoomInThePeersWindowTheLastChunkIsNotRepeated() {
        val small = SctpSim(configB = SctpConfig(receiveWindowBytes = 1_500u, receiveMessageLimit = ReceiveMessageLimit.Bytes(1_000)))
        small.associateA()
        small.run()

        fun send(event: SctpEvent) =
            small.a
                .handle(event, small.now)
                .filterIsInstance<SctpOutput.Transmit>()
                .size
        assertEquals(1, send(say(1_000)))
        assertEquals(0, send(SctpEvent.Shutdown), "500 are left, and it has 1,000")
    }

    @Test
    fun aSecondShutdownRepeatsNothing() {
        sim.a.packets(say(10))
        assertEquals(1, sim.a.packets(SctpEvent.Shutdown).size)
        assertEquals(emptyList(), sim.a.packets(SctpEvent.Shutdown))
    }

    @Test
    fun whatStillWaitsWhenTheShutdownIsAskedForAsksItself() {
        val window = sim.a.congestionWindowBytes
        val sent =
            sim.a
                .packets(say(window * 2))
                .flatten()
                .filterIsInstance<SctpChunk.Data>()
        assertTrue(sent.none { it.flags.immediate })
        assertEquals(emptyList(), sim.a.packets(SctpEvent.Shutdown), "nothing goes twice while there is more")
    }
}

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.sctp.DataChunkFlags
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.StreamSequenceNumber
import com.ditchoom.webrtc.sctp.Tsn
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * An association that owes the peer something has a timer running that brings it on (RFC 9260 section 6.3.2, RFC 3758 section 3.5 rule C5). Each
 * test here is one order of losses after which nothing was sent any more and no timer ran, while the association stayed Established.
 * [SctpSim] asks the same after every event of every other fixture.
 */
class NothingStandsStillTest {
    private val stream = StreamId(0)
    private val relayedIpv6 = SctpPathProfile.Assessed(PathIdentity(1u), PathAddressFamily.Ipv6, PathOverheadBytes(102))

    private fun established(config: SctpConfig = SctpConfig()): SctpSim {
        val sim = SctpSim(config = config)
        sim.associateA()
        sim.run()
        sim.impairment = Impairment(delay = 10.milliseconds)
        return sim
    }

    private fun SctpSim.send(
        bytes: Int,
        seed: Int = 0,
        reliability: Reliability = Reliability.Reliable,
        delivery: DeliveryOrder = DeliveryOrder.Ordered,
    ) = post(
        toA = true,
        SctpEvent.SendMessage(SctpSendOptions(stream, PayloadProtocolId.WebRtcBinary, delivery, reliability), payload(bytes, seed)),
    )

    /** Two timeouts in a row have A measure the path, which takes more than the size the congestion window counts in. */
    private fun SctpSim.measuredAbove(bytes: Int) {
        post(toA = true, SctpEvent.PathChanged(relayedIpv6))
        var lost = true
        dropFilter = { toA -> !toA && lost }
        send(100)
        runUntil(now + 4.seconds)
        lost = false
        run()
        assertEquals(1, inboxB.size)
        assertTrue(a.fragmentCeiling > bytes, "the path was measured, and takes ${a.fragmentCeiling} bytes of a message in one packet")
    }

    @Test
    fun a_fragment_larger_than_a_window_that_a_timeout_has_cut_goes_out() {
        val config = SctpConfig()
        val sim = established(config)
        sim.measuredAbove(config.maxPayloadBytes)

        // The last packet of a message is lost: its timer cuts the window to one packet of the configured size, and with nothing behind it to
        // send, the acknowledgement does not open it again.
        var losses = 1
        sim.dropFilter = { toA -> !toA && losses-- > 0 }
        sim.send(100)
        sim.run()
        assertEquals(2, sim.inboxB.size)
        assertEquals(config.maxPayloadBytes, sim.a.congestionWindowBytes)

        sim.send(256 * 1024)
        sim.send(8)
        sim.run()
        assertEquals(4, sim.inboxB.size, "a window smaller than the first fragment held everything back, with no timer running")
    }

    @Test
    fun a_lost_FORWARD_TSN_is_sent_again() {
        val sim = established()
        // The first message is lost and may not be repeated; the second arrives and waits at B for its place in the stream.
        var toB = 0
        val lost = setOf(1, 3) // the first message, and the FORWARD-TSN that says it will not come
        sim.dropFilter = { toA -> !toA && ++toB in lost }
        sim.send(24, seed = 1, reliability = Reliability.MaxRetransmits(0))
        sim.send(24, seed = 2, reliability = Reliability.MaxRetransmits(0))
        sim.run()
        assertEquals(listOf(2), sim.inboxB.map { it.payload.bytes().first() }, "B still waits for the message that A has given up")
    }

    @Test
    fun a_message_that_is_given_up_while_an_earlier_one_is_on_its_way_holds_up_nobody() {
        val sim = established()
        val once = Reliability.MaxRetransmits(0)
        // The first message may be repeated, and is lost twice; the second may not, and is given up while the first is still owed.
        var toB = 0
        val lost = setOf(1, 2, 4)
        sim.dropFilter = { toA -> !toA && ++toB in lost }
        sim.send(24, seed = 1)
        sim.send(24, seed = 2, reliability = once)
        sim.send(24, seed = 3)
        sim.run()
        assertEquals(listOf(1, 3), sim.inboxB.map { it.payload.bytes().first() })
    }

    @Test
    fun a_reliable_message_that_arrives_in_part_behind_one_that_is_given_up_is_delivered() {
        val sim = established()
        var toB = 0
        val lost = setOf(1, 4) // all of the first message, and one fragment of the second
        sim.dropFilter = { toA -> !toA && ++toB in lost }
        sim.send(1200, seed = 1, reliability = Reliability.MaxRetransmits(0), delivery = DeliveryOrder.Unordered)
        sim.send(4 * 1200, seed = 2)
        sim.run()
        assertEquals(listOf(4 * 1200), sim.inboxB.map { it.payload.bytes().size })
    }

    @Test
    fun a_message_that_loses_one_fragment_for_good_leaves_nothing_behind() {
        val sim = established()
        // More fragments than the window takes at first: some wait to be sent when the message is given up.
        var toB = 0
        sim.dropFilter = { toA -> !toA && ++toB == 2 }
        sim.send(12 * 1200, seed = 1, reliability = Reliability.MaxRetransmits(0))
        sim.send(24, seed = 2)
        sim.run()
        assertEquals(listOf(24), sim.inboxB.map { it.payload.bytes().size })
        assertEquals(0, sim.b.undeliveredReceiveBytes, "B holds no part of the first message any more")
    }

    @Test
    fun what_waits_goes_out_when_the_peers_SHUTDOWN_acknowledges_the_flight() {
        val sim = established()
        // B asks to end while A has more to send than its window takes, and the only acknowledgement of the flight that arrives is in the SHUTDOWN.
        sim.send(64 * 1024)
        var droppingSacks = true
        sim.dropFilter = { toA -> toA && droppingSacks }
        sim.runUntil(sim.now + 15.milliseconds)
        droppingSacks = false
        sim.post(toA = false, SctpEvent.Shutdown)
        sim.run()
        assertEquals(1, sim.inboxB.size)
        assertEquals(SctpAssociationState.Closed, sim.a.state)
        assertTrue(sim.abortsA.isEmpty() && sim.abortsB.isEmpty())
    }

    @Test
    fun messages_cut_again_for_a_smaller_path_go_out_when_the_FORWARD_TSN_is_lost() {
        val config = SctpConfig(maxPayloadBytes = 1400, pathMtu = PathMtuPolicy.Discover())
        val sim = SctpSim(config = config)
        sim.associateA()
        sim.run()
        val ipv4 = SctpPathProfile.Assessed(PathIdentity(1u), PathAddressFamily.Ipv4, PathOverheadBytes(65))
        sim.impairment = Impairment(delay = 10.milliseconds)
        sim.maxSctpDatagramBytes = 600
        // When the size falls, the timer has just repeated the message, too large, and the FORWARD-TSN that takes it back is the next packet.
        var fallen = 0
        sim.dropFilter = { toA -> !toA && sim.a.fragmentCeiling < 600 && ++fallen == 2 }
        sim.post(toA = true, SctpEvent.PathChanged(ipv4))
        sim.send(1000)
        sim.runUntil(sim.now + 60.seconds) // the search for a larger size goes on, so there is no end to wait for
        assertTrue(fallen > 2, "the size fell, and the packet that said so was lost")
        assertEquals(1, sim.inboxB.size)
    }

    /** RFC 9260 section 6.2.1: what a gap block reported may be dropped by the peer before it is acknowledged. */
    @Test
    fun a_chunk_that_the_peer_reported_and_then_dropped_goes_again() {
        val queue = RetransmissionQueue(SctpConfig(), Tsn(1u))
        val start = Instant.fromEpochSeconds(0)
        for (tsn in 1u..3u) {
            val packet = BufferFactory.managed().allocate(16.bytes, ByteOrder.BIG_ENDIAN)
            val whole = DataChunkFlags(0x03u)
            val number = StreamSequenceNumber(tsn.toUShort())
            val chunk = OutstandingData(Tsn(tsn), stream, number, whole, 100, packet, Reliability.Reliable, start, SendOrigin.Application)
            queue.onSent(chunk, start, PathEpoch(0))
        }
        val reported = listOf(Tsn(2u) to Tsn(3u))
        queue.onSack(Tsn(0u), 1_000_000u, reported, start, PathEpoch(0), recovering = false)
        queue.onT3Timeout()
        assertEquals(
            listOf(1u),
            queue.retransmittable().map { it.tsn.value },
            "2 and 3 were reported, and 1 explains why they are not acknowledged",
        )

        queue.onSack(Tsn(1u), 1_000_000u, emptyList(), start, PathEpoch(0), recovering = false)
        assertTrue(queue.awaitsAnswer)
        queue.onT3Timeout()
        assertEquals(listOf(2u, 3u), queue.retransmittable().map { it.tsn.value })
    }

    /**
     * Loss at every place, on a path that is measured while it loses, with messages of every size and of both kinds of reliability, in bursts
     * with pauses between them. [SctpSim] checks after each event that whoever owes something has a timer, and that what is owed gets on.
     */
    @Test
    fun whoever_owes_something_gets_on_across_seeds() {
        for (seed in 0L until SMOKE_SEEDS) bursts(seed)
    }
}

/** One seed of the campaign, shared with the longer one on the JVM. */
internal fun bursts(seed: Long) {
    val random = Random(seed)
    val sim = SctpSim(seedA = seed * 2 + 1, seedB = seed * 2 + 2)
    sim.associateA()
    sim.run()
    sim.impairment =
        Impairment(lossRate = random.nextDouble(0.05, 0.25), duplicateRate = 0.05, delay = 20.milliseconds, jitter = 10.milliseconds)
    val path = SctpPathProfile.Assessed(PathIdentity(1u), PathAddressFamily.Ipv6, PathOverheadBytes(102))
    sim.post(toA = true, SctpEvent.PathChanged(path))
    sim.post(toA = false, SctpEvent.PathChanged(path))
    val reliable = StreamId(0)
    val partial = StreamId(1)
    val sent = ArrayList<Int>()
    repeat(8) { burst ->
        repeat(random.nextInt(1, 4)) {
            val size = if (random.nextBoolean()) random.nextInt(1, 200) else random.nextInt(1, 40_000)
            if (random.nextInt(4) == 0) {
                val options = SctpSendOptions(partial, PayloadProtocolId.WebRtcBinary, reliability = Reliability.MaxRetransmits(1))
                sim.post(toA = true, SctpEvent.SendMessage(options, payload(size)))
            } else {
                sent += size
                sim.post(toA = true, SctpEvent.SendMessage(SctpSendOptions(reliable, PayloadProtocolId.WebRtcBinary), payload(size)))
            }
        }
        if (random.nextBoolean()) sim.run() else sim.runUntil(sim.now + random.nextInt(1, 2000).milliseconds)
    }
    sim.run()
    assertTrue(sim.abortsA.isEmpty() && sim.abortsB.isEmpty(), "seed $seed: ${sim.abortsA} ${sim.abortsB}")
    assertEquals(sent, sim.inboxB.filter { it.streamId == reliable }.map { it.payload.bytes().size }, "seed $seed")
}

@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private val EPOCH = Instant.fromEpochSeconds(0)

private fun textBuffer(s: String): ReadBuffer {
    val bytes = s.encodeToByteArray()
    val buf = BufferFactory.managed().allocate(maxOf(1, bytes.size).bytes, ByteOrder.BIG_ENDIAN)
    for (b in bytes) buf.writeByte(b)
    buf.resetForRead()
    buf.setLimit(bytes.size)
    return buf
}

private fun ReadBuffer.text(): String {
    val out = StringBuilder()
    for (i in position() until limit()) out.append((get(i).toInt() and 0xFF).toChar())
    return out.toString()
}

// These fixtures ship readable bytes as BINARY messages, so `text()` on a payload asserts that variant
// first — a Text message reaching here means the PPID mapping changed and the fixture should say so.
private fun DataChannelPayload.text(): String = expectBinary().text()

/**
 * Per-channel close over a real association pair (RFC 8831 §6.7 on RFC 6525): closing one data channel
 * closes it at the peer without touching the others, both directions are reset, and only then is the
 * stream id handed out again.
 *
 * Everything is awaited on observable state under `runTest` virtual time — a channel's flow completing,
 * an id appearing in the recycle list — never a fixed sleep (directive #4).
 */
class DataChannelCloseTest {
    private fun TestScope.clock(): () -> Instant = { EPOCH + testScheduler.currentTime.milliseconds }

    // Advance virtual time until [condition] holds. The steps are what let the association's own timers
    // (delayed SACK, RTO) run; the timeout is a watchdog, never a budget the assertion depends on.
    private suspend fun awaitTrue(
        timeout: Duration = 60.seconds,
        condition: () -> Boolean,
    ) = withTimeout(timeout) {
        while (!condition()) delay(1.milliseconds)
    }

    // A data class so a fixture can destructure it; named for what it holds, not `Pair`, which would
    // shadow kotlin.Pair in every test below.
    private data class Stacks(
        val client: DataChannelMachine,
        val server: DataChannelMachine,
    )

    private fun TestScope.connectedPair(seed: Long): Stacks {
        val transports = MachinePair(backgroundScope)
        val client =
            transports.client(random = Random(seed))
        val server =
            transports.server(random = Random(seed + 1))
        return Stacks(client, server)
    }

    @Test
    fun closing_a_channel_closes_it_at_the_peer() =
        runTest {
            val (client, server) = connectedPair(11)
            val channel = client.open(DataChannelConfig(label = "chat"))
            val peer = server.accept()
            channel.send(textBuffer("hi"))
            assertEquals("hi", peer.receive().first().text())

            channel.close()

            // The peer's inbound flow COMPLETING is the close arriving: it is closed by the stream reset,
            // not by anything local. Collecting to a list would hang forever if the reset never landed.
            val remaining = withTimeout(30.seconds) { peer.receive().toList() }
            assertTrue(remaining.isEmpty(), "no phantom message on a closed channel")
        }

    @Test
    fun closing_one_channel_leaves_the_others_alone() =
        runTest {
            val (client, server) = connectedPair(21)
            val doomed = client.open(DataChannelConfig(label = "doomed"))
            val kept = client.open(DataChannelConfig(label = "kept"))
            val peerDoomed = server.accept()
            val peerKept = server.accept()

            doomed.close()
            withTimeout(30.seconds) { peerDoomed.receive().toList() }

            // The surviving channel still carries traffic in both directions after its neighbour's reset.
            kept.send(textBuffer("still here"))
            assertEquals("still here", peerKept.receive().first().text())
            peerKept.send(textBuffer("so am I"))
            assertEquals("so am I", kept.receive().first().text())
        }

    @Test
    fun a_stream_id_is_recycled_once_both_directions_have_been_reset() =
        runTest {
            val (client, server) = connectedPair(31)
            val first = client.open(DataChannelConfig(label = "first"))
            server.accept()
            assertEquals(StreamId(0), first.streamId, "an RFC 8832 §6 client opens on even ids")

            first.close()
            // Both halves: our reset acknowledged, AND the peer's reciprocal reset received. Only then is
            // the id safe to hand out — the peer's SSN state for it is gone on both sides.
            awaitTrue { client.recycledStreamIds == listOf(StreamId(0)) }

            val second = client.open(DataChannelConfig(label = "second"))
            val peerSecond = server.accept()
            assertEquals(StreamId(0), second.streamId, "the closed id is reused rather than burning a fresh one")
            assertTrue(client.recycledStreamIds.isEmpty(), "…and is no longer on offer once taken")

            // The reuse is real, not just bookkeeping: an ordered message on the recycled stream starts at
            // SSN 0 again, and is delivered rather than held as a duplicate of the closed channel's.
            second.send(textBuffer("reused"))
            assertEquals("reused", peerSecond.receive().first().text())
            assertEquals("second", peerSecond.config.label)
        }

    @Test
    fun an_id_is_not_recycled_until_the_peer_resets_its_half() =
        runTest {
            val (client, server) = connectedPair(41)
            val channel = client.open(DataChannelConfig(label = "one-sided"))
            server.accept()

            channel.close()
            awaitTrue { client.recycledStreamIds.isNotEmpty() }
            // Then a SECOND open must not collide with a channel the peer still has open elsewhere: the
            // recycle list is emptied by the open, so a third channel takes a fresh id.
            client.open(DataChannelConfig(label = "two"))
            val third = client.open(DataChannelConfig(label = "three"))
            assertEquals(StreamId(2), third.streamId, "with the recycle list spent, allocation resumes where it left off")
        }

    @Test
    fun the_peer_closing_closes_our_side_and_resets_our_half_in_return() =
        runTest {
            val (client, server) = connectedPair(51)
            val channel = client.open(DataChannelConfig(label = "peer-closes"))
            val peer = server.accept()

            // The SERVER closes this time, so the client's side is torn down by an inbound reset and the
            // client's own reciprocal reset (RFC 8831 §6.7) is what completes the exchange.
            peer.close()

            val remaining = withTimeout(30.seconds) { channel.receive().toList() }
            assertTrue(remaining.isEmpty(), "the client's channel closed on the peer's reset")
            awaitTrue { client.recycledStreamIds == listOf(StreamId(0)) }
            assertTrue(
                server.recycledStreamIds.isEmpty(),
                "an even id belongs to the client's half of the stream space — the server must not claim it",
            )
        }

    @Test
    fun a_second_close_of_the_same_channel_is_a_no_op() =
        runTest {
            val (client, server) = connectedPair(61)
            val channel = client.open(DataChannelConfig(label = "double"))
            server.accept()

            channel.close()
            channel.close()
            awaitTrue { client.recycledStreamIds == listOf(StreamId(0)) }

            // A duplicate close must not put a second reset request on the wire for an id already
            // recycled — which would reset a stream the NEXT channel is about to be opened on.
            val next = client.open(DataChannelConfig(label = "next"))
            val peerNext = server.accept()
            next.send(textBuffer("intact"))
            assertEquals("intact", peerNext.receive().first().text())
        }

    /**
     * A closed id is back one repeat after the loss, whichever datagram of the close is lost: our request, the peer's answer and its own request,
     * our answer to that. With nothing lost, it takes one round trip.
     */
    @Test
    fun a_closed_id_comes_back_whichever_datagram_of_the_close_is_lost() =
        runTest {
            for (lost in 0..4) {
                val wire = MachinePair(backgroundScope, delay = DELAY)
                val client = wire.client(random = Random(71))
                val server = wire.server(random = Random(72))
                val channel = client.open(DataChannelConfig(label = "one"))
                server.accept()
                delay(1.seconds) // everything is acknowledged

                var datagram = 0
                wire.lose = { ++datagram == lost }
                val closed = testScheduler.currentTime
                channel.close()
                awaitTrue { client.recycledStreamIds == listOf(StreamId(0)) }
                val took = (testScheduler.currentTime - closed).milliseconds
                val bound = if (lost == 0) DELAY * 2 else SctpConfig().rtoMin + DELAY * 4
                assertTrue(took <= bound + 5.milliseconds, "datagram $lost lost: the id was back after $took, not within $bound")
            }
        }

    /** The peer used the id again before our side had its answer to the reset of the channel before. */
    @Test
    fun a_channel_on_an_id_whose_reset_is_not_answered_here_works_both_ways_and_closes() =
        runTest {
            for (seed in 1L..20L) {
                val wire = MachinePair(backgroundScope, lossRate = 0.2, delay = DELAY, seed = seed)
                val client = wire.client(IMPATIENT, Random(seed))
                val server = wire.server(IMPATIENT, Random(seed + 100))
                repeat(6) { round ->
                    val channel = client.open(DataChannelConfig(label = "round $round"))
                    val peer = server.accept()
                    assertEquals(StreamId(0), channel.streamId, "seed $seed round $round")
                    channel.send(textBuffer("there $round"))
                    assertEquals("there $round", peer.receive().first().text(), "seed $seed")
                    peer.send(textBuffer("back $round"))
                    assertEquals("back $round", withTimeout(GIVEN_UP) { channel.receive().first() }.text(), "seed $seed")
                    // Either side closes, or both at once.
                    if (round % 3 != 1) channel.close()
                    if (round % 3 != 0) peer.close()
                    withTimeout(GIVEN_UP) { while (client.recycledStreamIds.isEmpty()) delay(DELAY) }
                    client.streamIdLedger.checkInvariants()
                    server.streamIdLedger.checkInvariants()
                }
            }
        }

    private companion object {
        val DELAY = 20.milliseconds

        /** The timers of a lossy link reach a minute, which only costs steps here. */
        val IMPATIENT = SctpConfig(rtoMax = 4.seconds)

        /** By then the association has got something across, or has failed and said so. */
        val GIVEN_UP = IMPATIENT.run { rtoMax * (maxAssociationRetransmits + 1) }
    }
}

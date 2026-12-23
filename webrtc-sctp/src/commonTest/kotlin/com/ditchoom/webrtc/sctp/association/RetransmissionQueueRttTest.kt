@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.sctp.DataChunkFlags
import com.ditchoom.webrtc.sctp.ForwardTsnStream
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.StreamSequenceNumber
import com.ditchoom.webrtc.sctp.Tsn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The RTT sample must be measured from the instant a chunk reached the **wire**, never from the instant
 * the application enqueued it (directive #5 fixture).
 *
 * A fragment waits in `pendingSend` for as long as cwnd and the peer's receive window say it must, so on
 * any bulk transfer the gap between enqueue and first transmission is queueing delay — often far larger
 * than the path RTT. Folding it into the sample inflates SRTT, which inflates RTO, which makes every
 * subsequent loss recovery slow. The regression this pins measured `now - firstSentAt`, where
 * `firstSentAt` was stamped in `onSendMessage` (the enqueue path) rather than in `trySend`.
 *
 * Deterministic and clock-free: every instant is supplied, so this asserts a computed value rather than
 * a wall-clock budget (directive #4).
 */
class RetransmissionQueueRttTest {
    private val t0 = Instant.fromEpochSeconds(100)
    private val queueDelay = 900.milliseconds
    private val pathRtt = 40.milliseconds
    private val epoch = PathEpoch(0)

    private fun chunk(
        tsn: Tsn,
        enqueuedAt: Instant,
        reliability: Reliability = Reliability.Reliable,
        ssn: UShort = 0u,
    ) = OutstandingData(
        tsn = tsn,
        streamId = StreamId(0),
        ssn = StreamSequenceNumber(ssn),
        flags = DataChunkFlags(0x03u), // B|E — one complete message
        bytes = 100,
        packet = BufferFactory.managed().allocate(16.bytes, ByteOrder.BIG_ENDIAN),
        reliability = reliability,
        enqueuedAt = enqueuedAt,
        origin = SendOrigin.Application,
    )

    /** The bug: a chunk that queued for 900 ms on a 40 ms path must sample 40 ms, not 940 ms. */
    @Test
    fun rtt_sample_excludes_time_spent_queued_before_transmission() {
        val queue = RetransmissionQueue(SctpConfig(), Tsn(1u))
        val data = chunk(Tsn(1u), enqueuedAt = t0)

        val transmittedAt = t0 + queueDelay
        queue.onSent(data, transmittedAt, epoch)
        val outcome =
            queue.onSack(
                Tsn(1u),
                advertisedReceiverWindow = 1_000_000u,
                gapAckBlocks = emptyList(),
                now = transmittedAt + pathRtt,
                epoch = epoch,
                recovering = false,
            )

        assertEquals(pathRtt, outcome.rttSample, "RTT must be measured from transmission, not from enqueue")
    }

    /** Karn's algorithm (RFC 4960 §6.3.1 C5): a retransmitted chunk's ack is ambiguous — no sample. */
    @Test
    fun retransmitted_chunk_yields_no_rtt_sample() {
        val queue = RetransmissionQueue(SctpConfig(), Tsn(1u))
        val data = chunk(Tsn(1u), enqueuedAt = t0)
        queue.onSent(data, t0, epoch)

        queue.markRetransmitted(data)
        val outcome =
            queue.onSack(
                Tsn(1u),
                advertisedReceiverWindow = 1_000_000u,
                gapAckBlocks = emptyList(),
                now = t0 + pathRtt,
                epoch = epoch,
                recovering = false,
            )

        assertNull(outcome.rttSample, "a retransmitted chunk cannot be attributed to one transmission")
    }

    /**
     * The state the old `lastSentAt: Instant = firstSentAt` seeding made representable: a chunk that never
     * reached the wire still carried an instant, so anything reading it got a plausible — and wholly
     * invented — sample. [RttOrigin.Untransmitted] carries no instant, so there is nothing to read.
     */
    @Test
    fun an_untransmitted_chunk_carries_no_transmission_instant() {
        val data = chunk(Tsn(1u), enqueuedAt = t0)
        assertTrue(data.rttOrigin is RttOrigin.Untransmitted, "a chunk begins with no transmission instant")
    }

    /**
     * The other half of the split: `maxPacketLifeTime` is measured from `send()` (W3C), so abandonment
     * *must* keep counting the queueing delay the RTT sample excludes. One instant cannot serve both,
     * which is why [OutstandingData.enqueuedAt] and [OutstandingData.rttOrigin] are separate.
     */
    @Test
    fun lifetime_abandonment_still_counts_from_enqueue() {
        val queue = RetransmissionQueue(SctpConfig(), Tsn(1u))
        val budget = 500.milliseconds
        val data = chunk(Tsn(1u), enqueuedAt = t0, reliability = Reliability.MaxLifetime(budget))

        // Transmitted late — after the lifetime budget already expired while it sat queued.
        queue.onSent(data, t0 + queueDelay, epoch)
        queue.abandonExpired(now = t0 + queueDelay)

        assertEquals(
            SctpChunk.ForwardTsn(Tsn(1u), listOf(ForwardTsnStream(StreamId(0), StreamSequenceNumber(0u)))),
            queue.forwardTsn(),
            "a message that spent its whole lifetime queued is abandoned",
        )
    }

    private fun givenUp(vararg numbers: Int): RetransmissionQueue {
        val queue = RetransmissionQueue(SctpConfig(), Tsn(1u))
        for ((index, number) in numbers.withIndex()) {
            queue.onSent(chunk(Tsn(1u + index.toUInt()), t0, Reliability.MaxLifetime(500.milliseconds), number.toUShort()), t0, epoch)
        }
        queue.abandonExpired(t0 + queueDelay)
        return queue
    }

    @Test
    fun a_FORWARD_TSN_names_the_last_message_that_is_given_up_also_behind_the_end_of_the_numbers() {
        assertEquals(
            SctpChunk.ForwardTsn(Tsn(3u), listOf(ForwardTsnStream(StreamId(0), StreamSequenceNumber(0u)))),
            givenUp(65_534, 65_535, 0).forwardTsn(),
        )
    }

    /** The peer has performed the reset, so it was past them; the SACK that says so can come later, or never. A number from before would skip messages. */
    @Test
    fun a_FORWARD_TSN_does_not_name_messages_from_before_a_reset_of_their_stream() {
        val queue = givenUp(4, 5)
        queue.forgetSkipped(StreamResetScope.Streams(setOf(StreamId(0))))
        assertEquals(SctpChunk.ForwardTsn(Tsn(2u), emptyList()), queue.forwardTsn())
    }

    /**
     * Karn's algorithm applied to space rather than time: a chunk sent before a path change and acked
     * after one produces a duration spanning two different networks, and folding it into SRTT describes
     * neither of them.
     *
     * The direction of the error is what makes it worth forbidding rather than tolerating. A migration
     * usually happens *because* the old path became slow or stopped answering, so the straddling sample
     * is systematically large — it inflates RTO on the path just moved to, at the exact moment recovery
     * matters most. A sample that is merely noisy would average out; this one does not.
     */
    @Test
    fun a_sample_straddling_a_path_change_is_refused() {
        val queue = RetransmissionQueue(SctpConfig(), Tsn(1u))
        val data = chunk(Tsn(1u), enqueuedAt = t0)
        queue.onSent(data, t0, epoch)

        val outcome =
            queue.onSack(
                Tsn(1u),
                advertisedReceiverWindow = 1_000_000u,
                gapAckBlocks = emptyList(),
                now = t0 + pathRtt,
                epoch = epoch.next(),
                recovering = false,
            )

        assertNull(
            outcome.rttSample,
            "a chunk transmitted on the previous path cannot measure the current one",
        )
    }

    /**
     * The guard must be an equality test on the epoch and nothing more — in particular it must not be an
     * ordering ("newer than"), because a chunk cannot be sent on a *later* epoch than the one being
     * acked and a comparison that admits one is a comparison that will admit the stale case too once the
     * counter is ever reused. Same epoch, sample; any other epoch, none.
     */
    @Test
    fun the_original_epoch_still_samples_after_the_ride_moves_on() {
        val queue = RetransmissionQueue(SctpConfig(), Tsn(1u))
        val later = epoch.next()
        val data = chunk(Tsn(1u), enqueuedAt = t0)
        queue.onSent(data, t0, later)

        val outcome =
            queue.onSack(
                Tsn(1u),
                advertisedReceiverWindow = 1_000_000u,
                gapAckBlocks = emptyList(),
                now = t0 + pathRtt,
                epoch = later,
                recovering = false,
            )

        assertEquals(pathRtt, outcome.rttSample, "a chunk sent and acked on one path must still sample it")
    }
}

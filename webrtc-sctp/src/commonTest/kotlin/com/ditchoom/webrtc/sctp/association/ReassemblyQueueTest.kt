package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.DataChunkFlags
import com.ditchoom.webrtc.sctp.ForwardTsnStream
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.StreamSequenceNumber
import com.ditchoom.webrtc.sctp.Tsn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Regression fixtures for the [ReassemblyQueue] defects the W5 adversarial-review gate found (directive
 * #5 — every fix ships its deterministic fixture). Each test fails against the pre-fix code.
 */
class ReassemblyQueueTest {
    private val stream0 = StreamId(0)

    private fun data(
        tsn: Int,
        ssn: Int = 0,
        streamId: StreamId = stream0,
        beginning: Boolean = true,
        ending: Boolean = true,
        unordered: Boolean = false,
        immediate: Boolean = false,
        payload: ReadBuffer = payload(4, seed = tsn),
    ): SctpChunk.Data =
        SctpChunk.Data(
            flags = DataChunkFlags.of(beginning = beginning, ending = ending, unordered = unordered, immediate = immediate),
            tsn = Tsn(tsn.toUInt()),
            streamId = streamId,
            streamSequenceNumber = StreamSequenceNumber(ssn.toUShort()),
            payloadProtocolId = PayloadProtocolId.WebRtcBinary,
            userData = payload,
        )

    // R3-F1: a received TSN more than 65535 above the (stalled) cumulative point must NOT produce a
    // malformed gap block (offset wraps to a u16 with end < start) — it is simply omitted.
    @Test
    fun gap_block_beyond_u16_offset_is_omitted_not_malformed() {
        val q = reassemblyQueue(peerInitialTsn = Tsn(100u))
        // TSN 100 is missing, so the cumulative point stays at 99 forever.
        q.receive(data(tsn = 200)) // offset 101 — a representable gap block
        q.receive(data(tsn = 100_000)) // offset 99901 — beyond a u16, must be dropped from the SACK

        val sack = q.buildSack(SctpConfig().receiveWindowBytes)
        assertEquals(Tsn(99u), sack.cumulativeTsnAck)
        assertTrue(sack.gapAckBlocks.all { it.end >= it.start }, "no malformed (end < start) gap block")
        assertTrue(
            sack.gapAckBlocks.all { (it.start.toInt() and 0xFFFF) <= 0xFFFF && (it.end.toInt() and 0xFFFF) <= 0xFFFF },
            "all offsets fit u16",
        )
        // The representable near gap is reported; the far one is not.
        assertEquals(1, sack.gapAckBlocks.size, "only the in-range gap block is emitted")
        assertEquals(
            101,
            sack.gapAckBlocks
                .first()
                .start
                .toInt(),
            "offset of TSN 200 above cum 99",
        )
    }

    // R3-F3: RFC 7053 SACK-IMMEDIATELY 'I' bit forces a prompt SACK even for perfectly in-order data.
    @Test
    fun i_bit_requests_immediate_sack() {
        val q = reassemblyQueue(peerInitialTsn = Tsn(1u))
        q.receive(data(tsn = 1, immediate = false))
        // In-order, no I-bit → delayed SACK is fine.
        assertTrue(!q.sackImmediatelyRequested, "in-order non-immediate data does not force a SACK")
        q.buildSack(SctpConfig().receiveWindowBytes)
        q.receive(data(tsn = 2, immediate = true))
        assertTrue(q.sackImmediatelyRequested, "the I bit forces an immediate SACK (RFC 7053)")
    }

    // R3-F5: a B..E run whose fragments claim different streams must not be spliced into one message.
    @Test
    fun fragments_from_different_streams_are_not_spliced() {
        val q = reassemblyQueue(peerInitialTsn = Tsn(1u))
        val begin = data(tsn = 1, streamId = StreamId(1), beginning = true, ending = false, unordered = true)
        val end = data(tsn = 2, streamId = StreamId(2), beginning = false, ending = true, unordered = true)
        val delivered = q.delivered(begin) + q.delivered(end)
        assertEquals(0, delivered.size, "a stream-discontinuous B..E run is not assembled")
    }

    // RFC 3758 section 3.6: "immediately make available for delivery stream sequence numbers earlier than or equal to the stream sequence number
    // listed". The sender gives up what it has no acknowledgement for, which may have arrived all the same.
    @Test
    fun a_message_that_arrived_whole_is_delivered_when_a_FORWARD_TSN_passes_it() {
        val q = reassemblyQueue(peerInitialTsn = Tsn(1u))
        // Deliver ordered ssn=1 first (held: we still expect ssn=0).
        val held = q.delivered(data(tsn = 2, ssn = 1))
        assertEquals(0, held.size, "ssn=1 is held while ssn=0 is missing")
        // Peer abandons ssn=0 and ssn=1: FORWARD-TSN to cum TSN 2, stream0 skip to ssn 1.
        val afterForward = q.onForwardTsn(Tsn(2u), listOf(ForwardTsnStream(stream0, StreamSequenceNumber(1u))))
        assertEquals(listOf(2), afterForward.map { it.payload.bytes().first() }, "it waited for ssn=0 only, which will not come")
        // A subsequent ssn=2 delivers immediately (expected advanced past the skip).
        val next = q.delivered(data(tsn = 3, ssn = 2))
        assertEquals(1, next.size, "delivery resumes at the SSN after the skip")
    }

    @Test
    fun a_FORWARD_TSN_skips_over_the_end_of_the_stream_sequence_numbers() {
        val q = reassemblyQueue(peerInitialTsn = Tsn(1u))
        // The stream has come as far as 65534.
        q.onForwardTsn(Tsn(1u), listOf(ForwardTsnStream(stream0, StreamSequenceNumber(30_000u))))
        q.onForwardTsn(Tsn(2u), listOf(ForwardTsnStream(stream0, StreamSequenceNumber(60_000u))))
        q.onForwardTsn(Tsn(3u), listOf(ForwardTsnStream(stream0, StreamSequenceNumber(65_533u))))
        assertEquals(0, q.delivered(data(tsn = 5, ssn = 65_535)).size)
        assertEquals(0, q.delivered(data(tsn = 7, ssn = 1)).size)
        // 65534 and 0 are given up.
        assertEquals(2, q.onForwardTsn(Tsn(6u), listOf(ForwardTsnStream(stream0, StreamSequenceNumber(0u)))).size, "65535, then 1")
        assertEquals(1, q.delivered(data(tsn = 8, ssn = 2)).size)
    }
}

/**
 * A queue over a receive window sized from [config] — the shape the association builds, so a fixture that
 * exercises the queue alone still exercises the same admission arithmetic.
 */
internal fun reassemblyQueue(
    peerInitialTsn: Tsn,
    config: SctpConfig = SctpConfig(),
): ReassemblyQueue = ReassemblyQueue(peerInitialTsn, config, ReceiveWindow(config.receiveWindowBytes, config.receiveOverrun))

/**
 * Ingest a chunk that is expected to be accepted, and return what became deliverable.
 *
 * Every fixture in this file predates the RFC 8841 §6 receive ceiling and the RFC 4960 §6.2 buffer
 * ceiling, and none of them approaches either, so a refusal here is a defect in the accounting rather than
 * a case under test — and it fails loudly instead of silently reading as "nothing became deliverable",
 * which is what an `emptyList()` fallback would have made it.
 *
 * The held-bytes ledger is checked on the way past, because every fixture in this file is a receive-side
 * fixture and that is where [ReassemblyQueue.heldBytesAgreeWithContents] says it should be checked.
 */
internal fun ReassemblyQueue.delivered(chunk: SctpChunk.Data): List<ReassembledMessage> {
    val ingest = receive(chunk)
    assertTrue(heldBytesAgreeWithContents(), "held-bytes ledger drifted after TSN ${chunk.tsn.value}")
    assertTrue(runsAgreeWithFragments(), "run index drifted after TSN ${chunk.tsn.value}")
    return when (ingest) {
        is ChunkIngest.Delivered -> ingest.messages
        ChunkIngest.RefusedForBuffer -> throw AssertionError("unexpected want-of-buffer refusal at TSN ${chunk.tsn.value}")
        is ChunkIngest.MessageTooLarge -> throw AssertionError("unexpected receive-ceiling refusal: $ingest")
    }
}

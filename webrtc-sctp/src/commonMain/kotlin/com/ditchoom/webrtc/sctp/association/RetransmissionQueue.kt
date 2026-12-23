@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.webrtc.sctp.DataChunkFlags
import com.ditchoom.webrtc.sctp.ForwardTsnStream
import com.ditchoom.webrtc.sctp.SctpChunk
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.StreamSequenceNumber
import com.ditchoom.webrtc.sctp.Tsn
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** The transmission lifecycle of one outstanding DATA chunk on the send side. */
internal enum class TxState {
    /** Sent, counted in flight size, awaiting acknowledgement. */
    InFlight,

    /** Marked for retransmission (fast-retransmit or T3-rtx); no longer counted in flight until re-sent. */
    NeedsRetransmit,

    /** Abandoned under partial reliability (RFC 3758) — will be skipped via FORWARD-TSN, never re-sent. */
    Abandoned,

    /**
     * Reported received by a SACK gap block, not yet by the cumulative ack. The peer may still renege on it (RFC 4960
     * section 6.2.1), so the encoded packet stays until the cumulative ack passes it; its bytes are already out of the flight.
     */
    GapAcked,
}

/**
 * Which optional SCTP extensions the peer advertised for **this** association (RFC 3758 FORWARD-TSN,
 * RFC 6525 stream reconfiguration), learned from its INIT/INIT-ACK or recovered from the state cookie.
 *
 * One value rather than two free-floating `var`s, because the two are established together and belong to
 * the association that learned them — so they must die together. Held separately, a teardown that clears
 * one and forgets the other leaves a stale capability believed of the *next* peer, and that asymmetry is
 * invisible at the point it matters (it reads as a plain field access). Replacing a single value at
 * establish and at teardown makes the half-cleared state unconstructible.
 *
 * Booleans here are the legitimate kind: each is a standalone advertised-or-not fact carrying no
 * correlated data, and nothing about one constrains the other.
 */
internal data class PeerExtensions(
    val forwardTsn: Boolean,
    val reConfig: Boolean,
) {
    companion object {
        /** No association, or one whose peer advertised nothing — the only safe default. */
        val None: PeerExtensions = PeerExtensions(forwardTsn = false, reConfig = false)
    }
}

/**
 * Whether an acknowledged chunk may yield an RTT sample, and from which instant (RFC 4960 §6.3.1 C4,
 * and Karn's algorithm at C5: a retransmitted chunk's ack is ambiguous, because which copy it answers is
 * unknowable).
 *
 * A sealed type rather than the obvious `lastSentAt: Instant` + `retransmitCount == 0` pair, because that
 * pair admits two states the protocol does not have: a transmission instant on a chunk that has never
 * been transmitted (the field has to be seeded with *something*, and seeding it with the enqueue instant
 * is exactly the bug this replaces), and a "0 retransmits" flag drifting out of step with the instant
 * beside it. Here the instant exists in precisely the one state that can produce a sample.
 */
internal sealed interface RttOrigin {
    /** Queued, not yet on the wire. No transmission instant exists, so no sample can be derived. */
    data object Untransmitted : RttOrigin

    /**
     * On the wire exactly once, at [transmittedAt] on the path identified by [epoch] — the only state
     * that may yield a sample, and only while that epoch is still the one being ridden.
     *
     * The epoch is carried rather than checked here because this type does not know what "now" is riding.
     * It is the second half of Karn's algorithm applied to space instead of time: [Ambiguous] says an ack
     * cannot be attributed to a particular *transmission*, and a stale epoch says it cannot be attributed
     * to a particular *path*. Both produce a duration that is arithmetically fine and describes nothing.
     */
    data class SingleTransmission(
        val transmittedAt: Instant,
        val epoch: PathEpoch,
    ) : RttOrigin

    /** Retransmitted at least once: Karn's algorithm forbids a sample, so no instant is carried. */
    data object Ambiguous : RttOrigin
}

/** What acknowledgements have said about a chunk being missing (RFC 9260 section 7.2.4). */
internal sealed interface LossReports {
    /** [count] in a row, since it was last sent. */
    data class Heard(
        val count: Int,
    ) : LossReports

    /** It has been repeated because of them. That happens once; from here on only the timer repeats it. */
    data object Answered : LossReports
}

/** Whether a SACK makes a chunk go again before its timer (RFC 9260 section 7.2.4). */
internal sealed interface FastRetransmit {
    data object None : FastRetransmit

    /** Chunks were marked; everything sent by now is numbered up to [upTo]. */
    data class Marked(
        val upTo: Tsn,
    ) : FastRetransmit
}

/**
 * One DATA chunk the sender is tracking for reliability (RFC 4960 §6.1).
 *
 * What is retained is the **fully encoded wire packet** ([packet]: common header + this one DATA chunk,
 * CRC32c already placed), not a copy of the user payload. The retransmission queue must own bytes that
 * outlive `send()` — the caller's payload is borrowed for the duration of one `handle` call — so exactly
 * one copy of the user data is architecturally required; encoding at accept time makes that copy *be*
 * the encode, instead of copying into an owned payload buffer and then copying again into the datagram
 * (directive #6). A retransmit is byte-identical to the original send by construction (same tag, ports,
 * TSN, flags, SSN, PPID, payload), so it is simply a fresh view of the same bytes — and the CRC is
 * computed once for the chunk's whole lifetime rather than once per transmission.
 *
 * The packet is owned here until the chunk is acked or abandoned and dropped from the queue, at which
 * point it is surfaced for release ([SctpOutput.ReclaimRetained]) rather than freed on the spot — the
 * driver may still be sending a view of it. [streamId], [ssn] and [flags] are kept because RFC 3758
 * abandonment reads them to build FORWARD-TSN; [reliability] and [enqueuedAt] drive the abandonment
 * decision itself.
 */
internal class OutstandingData(
    val tsn: Tsn,
    val streamId: StreamId,
    val ssn: StreamSequenceNumber,
    val flags: DataChunkFlags,
    /** Payload bytes this chunk contributes to the flight size / peer window (user data only). */
    val bytes: Int,
    /**
     * The encoded wire packet these bytes live in. Surfaced so the association can hand it back to the
     * driver when this chunk leaves the queue; nothing here frees it (see [wirePacket]).
     */
    val packet: PlatformBuffer,
    val reliability: Reliability,
    /**
     * When the application handed this fragment over — **not** when it reached the wire. It is the right
     * origin for [Reliability.MaxLifetime] (W3C `maxPacketLifeTime` is measured from `send()`, so a
     * message that spent its whole budget queued behind cwnd is correctly abandoned) and the **wrong**
     * origin for an RTT sample, which is what [rttOrigin] exists to keep separate.
     */
    val enqueuedAt: Instant,
    /**
     * Whose message this fragment belongs to (see [SendOrigin]).
     *
     * Carried on the fragment rather than looked up per stream, because a stream carries both kinds — the
     * DCEP OPEN and every application message on that channel ride the same stream id — so the id cannot
     * answer the question. It is what keeps `bufferedAmount` counting only what `send()` queued, at the
     * moment a fragment leaves the queue as well as when it entered.
     */
    val origin: SendOrigin,
) {
    /**
     * Whether this chunk can yield an RTT sample, and from when. A chunk sits in `pendingSend` for as long
     * as cwnd/rwnd say it must, so the gap between [enqueuedAt] and the first transmission is queueing
     * delay — measuring from the former inflates SRTT under any bulk transfer, which inflates RTO, which
     * makes loss recovery systematically slow.
     */
    var rttOrigin: RttOrigin = RttOrigin.Untransmitted

    var retransmitCount: Int = 0
    var lossReports: LossReports = LossReports.Heard(0)
    var txState: TxState = TxState.InFlight

    /** What was reported was about the send before. That it went once for reports is about the chunk, and stays. */
    fun forgetReports() {
        if (lossReports is LossReports.Heard) lossReports = LossReports.Heard(0)
    }

    /**
     * A fresh read view over the encoded packet, for the initial send and for every retransmit. The
     * position is pinned to 0 first so the view always spans the whole packet regardless of what a
     * previous holder did with its own view.
     *
     * **A view, not the buffer**, precisely so the driver can release what it is handed after each send
     * without touching bytes a later retransmit still needs — the [SctpOutput.Transmit.Retained] half of
     * the contract. On a pooled buffer that is one reference per transmission, balanced by the driver;
     * on a plain one it is free.
     */
    fun wirePacket(): PlatformBuffer {
        packet.position(0)
        return packet.slice()
    }
}

/** Whether this chunk still has to reach the peer and is bigger than a packet of [maxUserBytes] user data allows. */
internal fun OutstandingData.isStuckAbove(maxUserBytes: Int): Boolean =
    bytes > maxUserBytes && (txState == TxState.InFlight || txState == TxState.NeedsRetransmit)

/**
 * One message that went on the wire in fragments of a size the path no longer takes, taken out of the queue so it can be sent
 * again whole (RFC 9260 section 6.9: a fragment keeps its TSN and its size, so the message is the unit that can be re-cut).
 * [fragments] are in TSN order and still hold their encoded packets; [retired] are the leading fragments the cumulative ack had
 * already passed, kept by the queue for this moment and now the caller's to release.
 */
internal class SentMessage(
    val fragments: List<OutstandingData>,
    val retired: List<OutstandingData>,
    /** The application let this message go already (partial reliability): it is not sent again. */
    val letGo: Boolean,
)

/**
 * What one SACK did to the retransmission queue — applied by the association to RTT/cwnd/timers.
 *
 * [reclaimed] is the ownership half: the encoded packets of every chunk this SACK removed. They are
 * *returned*, never freed here, because a driver may still be sending a view of them — the association
 * turns each into an [SctpOutput.ReclaimRetained] ordered behind the sends that could race it.
 */
internal class SackOutcome(
    val bytesNewlyAcked: Int,
    val cumulativeAdvanced: Boolean,
    val rttSample: kotlin.time.Duration?,
    val fastRetransmit: FastRetransmit,
    val allDataAcknowledged: Boolean,
    val reclaimed: List<PlatformBuffer>,
)

/**
 * The send-side reliability engine (RFC 4960 §6.1–§6.2, §7.2.4 fast retransmit, RFC 3758 abandonment).
 * Holds the outstanding DATA chunks in TSN send order, processes incoming SACKs into an [SackOutcome],
 * marks chunks for fast/timeout retransmit, and abandons partially-reliable chunks past their limit —
 * advancing the [advancedPeerAckPoint] a FORWARD-TSN must carry. Pure state; the clock arrives as `now`.
 */
internal class RetransmissionQueue(
    private val config: SctpConfig,
    initialTsn: Tsn,
) {
    // Outstanding chunks in send order (LinkedHashMap preserves insertion = TSN order for our sends).
    private val outstanding = LinkedHashMap<UInt, OutstandingData>()

    /** The peer's cumulative ack point on our stream (RFC 4960 §6.1) — everything ≤ this is acked. */
    var cumulativeAckPoint: Tsn = Tsn(initialTsn.value - 1u)
        private set

    /**
     * Advanced Peer Ack Point (RFC 3758 §3.5): the TSN up to which the peer may treat data as acked
     * *including* our abandoned chunks. A FORWARD-TSN advances the peer's cum ack to here. Starts equal
     * to the cumulative ack point and only moves when a chunk is abandoned.
     */
    var advancedPeerAckPoint: Tsn = Tsn(initialTsn.value - 1u)
        private set

    /** Flight size (RFC 4960 §6.1): bytes of DATA sent but neither acked nor marked for retransmit. */
    var outstandingBytes: Int = 0
        private set

    /** The peer's most recently advertised receive window (RFC 4960 §6.2.1). */
    var peerReceiveWindow: UInt = config.receiveWindowBytes
        private set

    val isEmpty: Boolean get() = outstanding.isEmpty()

    /** Whether the peer still has something to answer: a chunk it has not acknowledged, or the FORWARD-TSN for what was abandoned (RFC 3758 section 3.5). */
    val awaitsAnswer: Boolean get() = outstanding.isNotEmpty() || cumulativeAckPoint.sackPrecedes(advancedPeerAckPoint)

    /**
     * The fragments the cumulative ack passed of a message whose last fragment it has not passed yet. At most one message can be
     * in that state (fragments of two messages do not interleave without I-DATA), so this is the whole cost of being able to send
     * a message again when its remaining fragments turn out to be too big for the path: one message's leading fragments.
     */
    private val straddle = ArrayList<OutstandingData>()

    private fun retire(
        data: OutstandingData,
        reclaimed: MutableList<PlatformBuffer>,
    ) {
        straddle += data
        if (data.flags.ending) releaseStraddle(reclaimed)
    }

    private fun releaseStraddle(reclaimed: MutableList<PlatformBuffer>) {
        for (d in straddle) reclaimed += d.packet
        straddle.clear()
    }

    /**
     * Every message that has a fragment still to reach the peer that is bigger than [maxUserBytes], in the order the messages were sent. The
     * fragments keep their TSNs and sizes, so only a new message under new TSNs can carry the data. Changes nothing: see [abandon].
     */
    fun stuckMessages(maxUserBytes: Int): List<SentMessage> {
        val chunks = ArrayList<OutstandingData>(straddle.size + outstanding.size)
        chunks.addAll(straddle)
        chunks.addAll(outstanding.values)
        val found = ArrayList<SentMessage>()
        var start = 0
        while (start < chunks.size) {
            var end = start
            while (end < chunks.size - 1 && !chunks[end].flags.ending) end++
            val group = chunks.subList(start, end + 1)
            start = end + 1
            if (group.none { it.isStuckAbove(maxUserBytes) }) continue
            val spent = group.any { it.txState == TxState.Abandoned } // the application let this message go already
            found += SentMessage(ArrayList(group), group.filter { it in straddle }, spent)
        }
        return found
    }

    /**
     * Abandons [messages], whole. The peer is told to skip their TSNs with a FORWARD-TSN once the ack point passes them. It never skips a
     * Stream Sequence Number for them: the new message takes the old one, so ordered delivery keeps its place. Their
     * [retired][SentMessage.retired] fragments are the caller's from now on.
     */
    fun abandon(messages: List<SentMessage>) {
        for (message in messages) {
            if (message.retired.isNotEmpty()) straddle.clear()
            for (data in message.fragments) {
                if (data.txState == TxState.InFlight) outstandingBytes -= data.bytes
                data.txState = TxState.Abandoned
            }
        }
        if (messages.isNotEmpty()) recomputeAdvancedAckPoint()
        if (outstandingBytes < 0) outstandingBytes = 0
    }

    fun setPeerReceiveWindow(rwnd: UInt) {
        peerReceiveWindow = rwnd
    }

    /** Register a freshly-sent chunk as outstanding (called after it is placed in a packet). */
    fun onSent(
        data: OutstandingData,
        now: Instant,
        epoch: PathEpoch,
    ) {
        // The first (and so far only) transmission: this is the instant an RTT sample must measure from,
        // and [epoch] is the path it measures across.
        data.rttOrigin = RttOrigin.SingleTransmission(now, epoch)
        outstanding[data.tsn.value] = data
        outstandingBytes += data.bytes
    }

    /** Whether [data] is the lowest TSN that is not acknowledged. */
    fun isFirst(data: OutstandingData): Boolean = outstanding.values.firstOrNull() === data

    /** What was sent and is not acknowledged, in TSN order. */
    fun inFlight(): List<OutstandingData> = outstanding.values.filter { it.txState == TxState.InFlight }

    /** Goes out once more while it still counts as in flight: an answer does not say which of the two it is for (Karn's algorithm). */
    fun markSentAgain(data: OutstandingData) {
        data.rttOrigin = RttOrigin.Ambiguous
        data.retransmitCount += 1
    }

    /** Whether the application's bounds let [data] go out once more (RFC 3758 section 3.5). */
    fun mayGoAgain(
        data: OutstandingData,
        now: Instant,
    ): Boolean =
        when (val r = data.reliability) {
            Reliability.Reliable -> true
            is Reliability.MaxRetransmits -> data.retransmitCount < r.maxRetransmits
            is Reliability.MaxLifetime -> now - data.enqueuedAt <= r.maxLifetime
        }

    /**
     * Chunks currently marked for retransmit, in TSN send order — the caller ([SctpAssociation.trySend])
     * sends them **paced by cwnd** (RFC 4960 §6.3.3 E3: the collapsed cwnd bounds how much of the lost
     * flight goes out at once), calling [markRetransmitted] as each is actually put on the wire. They are
     * not auto-flipped here, so an unsent remainder stays `NeedsRetransmit` for the next send opportunity.
     */
    fun retransmittable(): List<OutstandingData> = outstanding.values.filter { it.txState == TxState.NeedsRetransmit }

    /**
     * Mark one [NeedsRetransmit][TxState.NeedsRetransmit] chunk as (re)sent: back to [TxState.InFlight],
     * re-counted into the flight size, and its retransmit count bumped. Reports heard so far were about the send before.
     */
    fun markRetransmitted(data: OutstandingData) {
        data.txState = TxState.InFlight
        // Karn's algorithm (RFC 4960 §6.3.1 C5): from here on, an ack for this TSN cannot be attributed to
        // a particular transmission, so the chunk is permanently ineligible as an RTT sample.
        data.rttOrigin = RttOrigin.Ambiguous
        data.retransmitCount += 1
        data.forgetReports()
        outstandingBytes += data.bytes
    }

    /**
     * Process a SACK (RFC 4960 §6.2.1): drop cumulatively- and gap-acked chunks, count missing reports
     * for fast retransmit (RFC 9260 section 7.2.4), sample RTT from a non-retransmitted cum-acked chunk (Karn's
     * algorithm, §6.3.1 C5), and refresh the peer receive window. [recovering]: a fast recovery goes on.
     */
    fun onSack(
        cumulativeTsnAck: Tsn,
        advertisedReceiverWindow: UInt,
        gapAckBlocks: List<Pair<Tsn, Tsn>>,
        now: Instant,
        epoch: PathEpoch,
        recovering: Boolean,
    ): SackOutcome {
        var bytesAcked = 0
        var rttSample: kotlin.time.Duration? = null
        var cumulativeAdvanced = false
        val reclaimed = ArrayList<PlatformBuffer>()

        // 1. Cumulative ack: everything at or before cumulativeTsnAck is acknowledged.
        val cumIterator = outstanding.entries.iterator()
        while (cumIterator.hasNext()) {
            val data = cumIterator.next().value
            if (data.tsn.sackPrecedes(cumulativeTsnAck) || data.tsn.value == cumulativeTsnAck.value) {
                if (data.txState == TxState.InFlight) {
                    bytesAcked += data.bytes
                    outstandingBytes -= data.bytes
                }
                // RTT from the highest singly-transmitted, cum-acked chunk (Karn's algorithm) — measured
                // from when it reached the wire, never from when it was queued.
                when (val origin = data.rttOrigin) {
                    is RttOrigin.SingleTransmission ->
                        // ...and only across the path it was sent on. A chunk transmitted before a
                        // migration and acked after one yields a duration that spans two networks; folding
                        // it into SRTT describes neither, and the error is systematically *large*, so it
                        // inflates RTO on the path we just moved to precisely when recovery matters most.
                        if (origin.epoch == epoch) rttSample = now - origin.transmittedAt
                    RttOrigin.Ambiguous, RttOrigin.Untransmitted -> Unit
                }
                cumIterator.remove()
                retire(data, reclaimed)
                cumulativeAdvanced = true
            }
        }
        if (cumulativeAckPoint.sackPrecedes(cumulativeTsnAck)) {
            cumulativeAckPoint = cumulativeTsnAck
            cumulativeAdvanced = true // also over what was given up, which is kept no longer than its FORWARD-TSN
        }
        if (advancedPeerAckPoint.sackPrecedes(cumulativeTsnAck)) advancedPeerAckPoint = cumulativeTsnAck
        skipped.removeAll { !cumulativeAckPoint.sackPrecedes(it.tsn) }

        // What was abandoned behind a chunk that was still on its way can be skipped now that the peer has that chunk (RFC 3758 section 3.5, rule C2).
        if (outstanding.values.firstOrNull()?.txState == TxState.Abandoned) recomputeAdvancedAckPoint()

        // The highest TSN a gap block acknowledges for the first time. A SACK that repeats what is known, as every duplicate brings, has none.
        var newlyAcked: Tsn = cumulativeTsnAck

        // 2. Gap ack blocks: absolute TSN ranges (offset from cumulativeTsnAck) that are also received.
        val gapRanges = gapAckBlocks.map { (start, end) -> start.value to end.value }
        var highestGapAcked = cumulativeTsnAck
        for ((_, end) in gapRanges) {
            val endTsn = Tsn(end)
            if (highestGapAcked.sackPrecedes(endTsn)) highestGapAcked = endTsn
        }
        for (data in outstanding.values) {
            if (data.txState != TxState.Abandoned && gapRanges.any { (s, e) -> inRange(data.tsn.value, s, e) }) {
                if (data.txState == TxState.InFlight) {
                    bytesAcked += data.bytes
                    outstandingBytes -= data.bytes
                }
                if (data.txState != TxState.GapAcked) newlyAcked = data.tsn
                data.txState = TxState.GapAcked // kept: the cumulative ack, not a gap block, frees it
            }
        }

        // 3. Missing reports (RFC 9260 section 7.2.4): a chunk is reported missing by a SACK that acknowledges a later one for the first time,
        // and while recovering by every one that moves the cumulative ack. Three reports repeat the chunk, once.
        var marked = false
        val reportedBelow = if (recovering && cumulativeAdvanced) highestGapAcked else newlyAcked
        if (gapRanges.isNotEmpty()) {
            for (data in outstanding.values) {
                val reports = data.lossReports
                if (data.txState != TxState.InFlight || reports !is LossReports.Heard || !data.tsn.sackPrecedes(reportedBelow)) continue
                if (reports.count + 1 < FAST_RETRANSMIT_THRESHOLD) {
                    data.lossReports = LossReports.Heard(reports.count + 1)
                } else {
                    data.lossReports = LossReports.Answered
                    data.txState = TxState.NeedsRetransmit
                    outstandingBytes -= data.bytes
                    marked = true
                }
            }
        }

        peerReceiveWindow = advertisedReceiverWindow
        if (outstandingBytes < 0) outstandingBytes = 0
        val fastRetransmit = if (marked) FastRetransmit.Marked(outstanding.values.last().tsn) else FastRetransmit.None
        return SackOutcome(bytesAcked, cumulativeAdvanced, rttSample, fastRetransmit, !awaitsAnswer, reclaimed)
    }

    /**
     * T3-rtx expiry (RFC 4960 §6.3.3): mark **all** currently in-flight chunks for retransmission — the
     * whole flight is presumed lost. When the first chunk that is not acknowledged is one that a gap block reported, the peer has dropped it
     * since (section 6.2.1 lets it), or it would have acknowledged it: then everything that gap blocks reported goes again too.
     */
    fun onT3Timeout() {
        val first = outstanding.values.firstOrNull() ?: return
        val dropped = first.txState == TxState.GapAcked && first.tsn == cumulativeAckPoint.next()
        for (data in outstanding.values) {
            if (data.txState == TxState.InFlight) {
                data.txState = TxState.NeedsRetransmit
                outstandingBytes -= data.bytes
            } else if (dropped && data.txState == TxState.GapAcked) {
                data.txState = TxState.NeedsRetransmit
            }
        }
        if (outstandingBytes < 0) outstandingBytes = 0
    }

    /**
     * RFC 3758 §3.5: abandon any partially-reliable chunk whose retransmit or lifetime budget is spent,
     * advancing [advancedPeerAckPoint] over the abandoned prefix. What a FORWARD-TSN says about it is [forwardTsn].
     */
    fun abandonExpired(now: Instant) {
        var anyAbandoned = false
        for (data in outstanding.values) {
            if (data.txState == TxState.Abandoned || data.txState == TxState.GapAcked) continue
            val expired =
                when (val r = data.reliability) {
                    Reliability.Reliable -> false
                    // Only what is lost needs another send. What is on its way for the last time may still arrive.
                    is Reliability.MaxRetransmits -> data.txState == TxState.NeedsRetransmit && data.retransmitCount >= r.maxRetransmits
                    is Reliability.MaxLifetime -> (now - data.enqueuedAt) > r.maxLifetime
                }
            if (expired) {
                abandon(data)
                anyAbandoned = true
            }
        }
        if (!anyAbandoned) return
        abandonWholeMessages()
        recomputeAdvancedAckPoint()
        if (outstandingBytes < 0) outstandingBytes = 0
    }

    private fun abandon(data: OutstandingData) {
        if (data.txState == TxState.InFlight) outstandingBytes -= data.bytes
        data.txState = TxState.Abandoned
        if (!data.flags.unordered) skipped += Skipped(data.tsn, data.streamId, data.ssn)
    }

    /** With one fragment goes the message (RFC 3758 section 3.5, rule A3): what the peer has of the others would wait for it for ever. */
    private fun abandonWholeMessages() {
        val message = ArrayList<OutstandingData>()
        for (data in outstanding.values) {
            if (data.flags.beginning) message.clear()
            message += data
            if (message.first().txState == TxState.Abandoned) {
                if (data.txState != TxState.Abandoned) abandon(data)
            } else if (data.txState == TxState.Abandoned) {
                for (part in message) if (part.txState != TxState.Abandoned) abandon(part)
            }
        }
    }

    /** Whether the last chunk that was sent belongs to an abandoned message of which more waits to be sent, see [adoptAbandoned]. */
    fun endsInsideAbandoned(): Boolean {
        val last = outstanding.values.lastOrNull() ?: return false
        return last.txState == TxState.Abandoned && !last.flags.ending
    }

    private class Skipped(
        val tsn: Tsn,
        val streamId: StreamId,
        val ssn: StreamSequenceNumber,
    )

    /** The abandoned chunks of ordered messages that the peer has not acknowledged as skipped. */
    private val skipped = ArrayList<Skipped>()

    /**
     * What the peer is to be told of the abandoned chunks (RFC 3758 section 3.5, rules C3 and C4), each time until it has answered: the new point, and
     * for every ordered stream the last message that is skipped up to there. A message beyond the point is not named yet: those before it on its
     * stream may still arrive.
     */
    fun forwardTsn(): SctpChunk.ForwardTsn {
        val last = LinkedHashMap<StreamId, Skipped>() // by TSN: a stream sequence number begins again at 0 behind 65535
        for (it in skipped) {
            if (advancedPeerAckPoint.sackPrecedes(it.tsn)) continue
            val known = last[it.streamId]
            if (known == null || known.tsn.sackPrecedes(it.tsn)) last[it.streamId] = it
        }
        return SctpChunk.ForwardTsn(advancedPeerAckPoint, last.map { (id, it) -> ForwardTsnStream(id, it.ssn) })
    }

    /** The streams of [scope] have begun anew: a FORWARD-TSN that named a number from before would skip messages that are numbered since. */
    fun forgetSkipped(scope: StreamResetScope) {
        skipped.removeAll { it.streamId in scope }
    }

    /** How many tracked chunks carry more user data than [maxUserBytes] — the RFC 8899 oversized backlog. */
    fun oversized(maxUserBytes: Int): Int = outstanding.values.count { it.isStuckAbove(maxUserBytes) }

    /**
     * Take the **unsent** [rest] of an abandoned message into the queue, already abandoned.
     *
     * A fragment still in `pendingSend` has had its TSN assigned (RFC 4960 §6.1 assigns at enqueue), so
     * simply dropping it would leave a hole the peer waits on forever — its cumulative TSN can never
     * advance past a number nothing will ever explain. Adopting it here is what lets one FORWARD-TSN cover
     * the whole stranded run, sent and unsent alike.
     *
     * Callers must adopt in TSN order and only for TSNs above everything already tracked, which is what
     * `pendingSend`'s own ordering guarantees.
     */
    fun adoptAbandoned(rest: List<OutstandingData>) {
        for (data in rest) {
            data.txState = TxState.NeedsRetransmit // never in flight
            abandon(data)
            outstanding[data.tsn.value] = data
        }
        recomputeAdvancedAckPoint()
    }

    /**
     * Chunks that must be discarded after a completed FORWARD-TSN (abandoned and now covered). Returns
     * their encoded packets for the association to hand back to the driver — see [SackOutcome.reclaimed].
     */
    fun purgeAbandonedThrough(tsn: Tsn): List<PlatformBuffer> {
        val reclaimed = ArrayList<PlatformBuffer>()
        val it = outstanding.entries.iterator()
        while (it.hasNext()) {
            val data = it.next().value
            if (data.txState == TxState.Abandoned &&
                (data.tsn.sackPrecedes(tsn) || data.tsn.value == tsn.value)
            ) {
                it.remove()
                reclaimed += data.packet
            }
        }
        if (reclaimed.isNotEmpty()) releaseStraddle(reclaimed) // the message the abandoned run belonged to is gone
        return reclaimed
    }

    /**
     * Drop every remaining chunk — the association is going away (teardown, abort, or a peer restart that
     * re-seeds the TCB). Returns their encoded packets for release, for the same reason every other
     * removal site does: this queue never frees what a driver may still be sending a view of.
     */
    fun drain(): List<PlatformBuffer> {
        val reclaimed = ArrayList<PlatformBuffer>(outstanding.size)
        for (data in outstanding.values) reclaimed += data.packet
        releaseStraddle(reclaimed)
        outstanding.clear()
        skipped.clear()
        outstandingBytes = 0
        return reclaimed
    }

    // Advance the Advanced Peer Ack Point over a contiguous run of abandoned/acked chunks from the
    // current cumulative ack point (RFC 3758 §3.5): the FORWARD-TSN can only skip a gapless prefix. A
    // TSN that is present-and-abandoned advances it; a TSN already removed (acked) below the highest
    // outstanding advances it too; a still-live (InFlight/NeedsRetransmit) chunk stops the walk.
    /**
     * RFC 3758 section 3.5, rule C2: over the chunks that are given up, and over unordered messages that gap blocks have reported whole, which the peer
     * has handed up already. Not over any other chunk that has arrived: a receiver may drop everything up to the point that is not handed up yet
     * (dcsctp does, and we did up to 0.35), and what is acknowledged does not come again. The peer's next SACK takes the point over those.
     */
    private fun recomputeAdvancedAckPoint() {
        val highest = highestOutstandingTsn()
        var candidate = cumulativeAckPoint
        while (candidate.sackPrecedes(highest)) {
            val next = candidate.next()
            val data = outstanding[next.value]
            candidate =
                when {
                    data == null || data.txState == TxState.Abandoned -> next
                    else -> endOfHandedUp(data) ?: break
                }
        }
        if (advancedPeerAckPoint.sackPrecedes(candidate)) advancedPeerAckPoint = candidate
    }

    /** The last TSN of the unordered message that begins with [first], when all of it is acknowledged by gap blocks. */
    private fun endOfHandedUp(first: OutstandingData): Tsn? {
        if (!first.flags.unordered || !first.flags.beginning) return null
        var data = first
        while (data.txState == TxState.GapAcked) {
            if (data.flags.ending) return data.tsn
            data = outstanding[data.tsn.next().value] ?: return null
        }
        return null
    }

    private fun highestOutstandingTsn(): Tsn = outstanding.values.maxByOrNull { it.tsn.value }?.tsn ?: cumulativeAckPoint

    // Wrap-aware absolute-TSN range membership (RFC 1982 serial space): a gap block whose absolute end
    // crosses the 2³² boundary has startAbs > endAbs, so a plain `in startAbs..endAbs` would be an empty
    // range and silently miss gap-acked chunks. Matches the serial-number discipline used elsewhere here.
    private fun inRange(
        tsn: UInt,
        startAbs: UInt,
        endAbs: UInt,
    ): Boolean = if (startAbs <= endAbs) tsn in startAbs..endAbs else tsn >= startAbs || tsn <= endAbs

    private companion object {
        private const val FAST_RETRANSMIT_THRESHOLD = 3
    }
}

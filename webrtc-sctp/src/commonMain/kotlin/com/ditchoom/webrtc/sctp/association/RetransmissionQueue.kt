@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.webrtc.sctp.DataChunkFlags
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
    val reliability: SctpReliability,
    /**
     * When the application handed this fragment over — **not** when it reached the wire. It is the right
     * origin for [SctpReliability.MaxLifetime] (W3C `maxPacketLifeTime` is measured from `send()`, so a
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

    /** Whether [data] is the lowest TSN that is not acknowledged. */
    fun isFirst(data: OutstandingData): Boolean = outstanding.values.firstOrNull() === data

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
                if (data.txState != TxState.NeedsRetransmit && data.txState != TxState.Abandoned) {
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
                reclaimed += data.packet
                cumulativeAdvanced = true
            }
        }
        if (cumulativeAckPoint.sackPrecedes(cumulativeTsnAck)) cumulativeAckPoint = cumulativeTsnAck
        if (advancedPeerAckPoint.sackPrecedes(cumulativeTsnAck)) advancedPeerAckPoint = cumulativeTsnAck

        // The highest TSN a gap block acknowledges for the first time. A SACK that repeats what is known, as every duplicate brings, has none.
        var newlyAcked: Tsn = cumulativeTsnAck

        // 2. Gap ack blocks: absolute TSN ranges (offset from cumulativeTsnAck) that are also received.
        val gapRanges = gapAckBlocks.map { (start, end) -> start.value to end.value }
        var highestGapAcked = cumulativeTsnAck
        for ((_, end) in gapRanges) {
            val endTsn = Tsn(end)
            if (highestGapAcked.sackPrecedes(endTsn)) highestGapAcked = endTsn
        }
        val gapIterator = outstanding.entries.iterator()
        while (gapIterator.hasNext()) {
            val data = gapIterator.next().value
            if (gapRanges.any { (s, e) -> inRange(data.tsn.value, s, e) }) {
                if (data.txState != TxState.NeedsRetransmit && data.txState != TxState.Abandoned) {
                    bytesAcked += data.bytes
                    outstandingBytes -= data.bytes
                }
                newlyAcked = data.tsn
                gapIterator.remove()
                reclaimed += data.packet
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
        return SackOutcome(bytesAcked, cumulativeAdvanced, rttSample, fastRetransmit, outstanding.isEmpty(), reclaimed)
    }

    /**
     * T3-rtx expiry (RFC 4960 §6.3.3): mark **all** currently in-flight chunks for retransmission — the
     * whole flight is presumed lost. Returns true if there was anything to retransmit.
     */
    fun onT3Timeout(): Boolean {
        var any = false
        for (data in outstanding.values) {
            if (data.txState == TxState.InFlight) {
                data.txState = TxState.NeedsRetransmit
                outstandingBytes -= data.bytes
                any = true
            }
        }
        if (outstandingBytes < 0) outstandingBytes = 0
        return any
    }

    /**
     * RFC 3758 §3.5: abandon any partially-reliable chunk whose retransmit or lifetime budget is spent,
     * advancing [advancedPeerAckPoint] over the abandoned prefix. Returns the per-stream `(streamId,
     * ssn)` skips a FORWARD-TSN must carry, or empty if nothing was abandoned.
     */
    fun abandonExpired(now: Instant): List<Pair<StreamId, StreamSequenceNumber>> {
        val abandonedStreams = LinkedHashMap<StreamId, StreamSequenceNumber>()
        var anyAbandoned = false
        for (data in outstanding.values) {
            if (data.txState == TxState.Abandoned) continue
            val expired =
                when (val r = data.reliability) {
                    SctpReliability.Reliable -> false
                    is SctpReliability.MaxRetransmits -> data.retransmitCount > r.maxRetransmits
                    is SctpReliability.MaxLifetime -> (now - data.enqueuedAt) > r.maxLifetime
                }
            if (expired) {
                if (data.txState == TxState.InFlight) outstandingBytes -= data.bytes
                data.txState = TxState.Abandoned
                anyAbandoned = true
                // For an ordered stream, the highest abandoned SSN advances the peer's stream state.
                if (!data.flags.unordered) {
                    val prev = abandonedStreams[data.streamId]
                    if (prev == null || prev.value < data.ssn.value) abandonedStreams[data.streamId] = data.ssn
                }
            }
        }
        if (anyAbandoned) recomputeAdvancedAckPoint()
        if (outstandingBytes < 0) outstandingBytes = 0
        return abandonedStreams.entries.map { it.key to it.value }
    }

    /** How many tracked chunks carry more user data than [maxUserBytes] — the RFC 8899 oversized backlog. */
    fun oversized(maxUserBytes: Int): Int = outstanding.values.count { it.txState != TxState.Abandoned && it.bytes > maxUserBytes }

    /**
     * Abandon every chunk larger than [maxUserBytes] — the path MTU dropped underneath them and the bytes
     * are already encoded, so they cannot be re-fragmented (RFC 4960 §6.1 retains the packet, and RFC 8260
     * I-DATA, which would allow re-segmentation, is deliberately not implemented here).
     *
     * The same mechanism as [abandonExpired] and deliberately so — RFC 3758's FORWARD-TSN is what tells the
     * peer to stop waiting for a TSN — but the **reason** is different in a way worth stating: an expired
     * chunk was abandoned because the application said it could be, while these are abandoned because the
     * path will not carry them at all. Retransmitting them instead is not a slower success, it is the
     * association's RFC 4960 §8.1 error budget being spent on packets that are dropped by definition.
     *
     * Returns the per-stream highest abandoned ordered SSN, exactly as [abandonExpired] does, for the
     * FORWARD-TSN the caller builds.
     */
    fun abandonOversized(maxUserBytes: Int): List<Pair<StreamId, StreamSequenceNumber>> {
        val abandonedStreams = LinkedHashMap<StreamId, StreamSequenceNumber>()
        var anyAbandoned = false
        for (data in outstanding.values) {
            if (data.txState == TxState.Abandoned || data.bytes <= maxUserBytes) continue
            if (data.txState == TxState.InFlight) outstandingBytes -= data.bytes
            data.txState = TxState.Abandoned
            anyAbandoned = true
            if (!data.flags.unordered) {
                val prev = abandonedStreams[data.streamId]
                if (prev == null || prev.value < data.ssn.value) abandonedStreams[data.streamId] = data.ssn
            }
        }
        if (anyAbandoned) recomputeAdvancedAckPoint()
        if (outstandingBytes < 0) outstandingBytes = 0
        return abandonedStreams.entries.map { it.key to it.value }
    }

    /**
     * Take an **unsent** chunk into the queue already abandoned.
     *
     * A fragment still in `pendingSend` has had its TSN assigned (RFC 4960 §6.1 assigns at enqueue), so
     * simply dropping it would leave a hole the peer waits on forever — its cumulative TSN can never
     * advance past a number nothing will ever explain. Adopting it here is what lets one FORWARD-TSN cover
     * the whole stranded run, sent and unsent alike.
     *
     * Callers must adopt in TSN order and only for TSNs above everything already tracked, which is what
     * `pendingSend`'s own ordering guarantees.
     */
    fun adoptAbandoned(data: OutstandingData) {
        data.txState = TxState.Abandoned
        outstanding[data.tsn.value] = data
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
        return reclaimed
    }

    /**
     * Drop every remaining chunk — the association is going away (teardown, abort, or a peer restart that
     * re-seeds the TCB). Returns their encoded packets for release, for the same reason every other
     * removal site does: this queue never frees what a driver may still be sending a view of.
     */
    fun drain(): List<PlatformBuffer> {
        val reclaimed = outstanding.values.map { it.packet }
        outstanding.clear()
        outstandingBytes = 0
        return reclaimed
    }

    // Advance the Advanced Peer Ack Point over a contiguous run of abandoned/acked chunks from the
    // current cumulative ack point (RFC 3758 §3.5): the FORWARD-TSN can only skip a gapless prefix. A
    // TSN that is present-and-abandoned advances it; a TSN already removed (acked) below the highest
    // outstanding advances it too; a still-live (InFlight/NeedsRetransmit) chunk stops the walk.
    private fun recomputeAdvancedAckPoint() {
        val highest = highestOutstandingTsn()
        var candidate = cumulativeAckPoint
        while (candidate.sackPrecedes(highest)) {
            val next = candidate.next()
            val data = outstanding[next.value]
            if (data == null || data.txState == TxState.Abandoned) {
                candidate = next
            } else {
                break
            }
        }
        if (advancedPeerAckPoint.sackPrecedes(candidate)) advancedPeerAckPoint = candidate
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

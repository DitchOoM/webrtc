@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.EndCarried
import com.ditchoom.io.datagram.PassingLayer
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.LinkKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Who the peer of a link has proven to be. */
@InternalDtlsApi
public sealed interface PeerIdentity {
    /** The link says nothing of it. */
    @InternalDtlsApi
    public data object Unproven : PeerIdentity

    /** It holds the key of the certificate with [fingerprint]. Whether that is the one that was promised is for whoever knows the promise. */
    @InternalDtlsApi
    public class Proven(
        public val fingerprint: CertificateFingerprint,
    ) : PeerIdentity {
        override fun toString(): String = "Proven(fingerprint=${fingerprint.sha256Hex})"
    }
}

/**
 * A DTLS endpoint as a socket [DatagramMachine]: the [DtlsEngine] core between one peer on the datagram link below and an
 * [upper] machine above, which is itself a [DatagramMachine] and sees the decrypted datagrams as datagrams from [peer] to
 * [local]. What the upper machine writes in its flush is sealed into records and sent to [peer].
 *
 * Point to point: a datagram from any other source or to any other local end is dropped. The handshake begins when the link below is
 * ready. The upper machine is told that its own is when the handshake is [DtlsState.Established], with who the peer has proven to be
 * ([PEER_IDENTITY]), and is called only while it is. It is told once that its link is lost: when the channel has failed or is
 * closed, or when the link below is.
 *
 * [local] is the one end this association has. When that is lost the association is over ([DtlsEnd.LinkLost]) and gives its keys and its
 * memory back at once.
 *
 * The record overhead is taken off [DatagramOutlet.maxPayload] before the upper machine sees it, and its path epoch is the
 * link's, so a layer above that sizes packets (SCTP) learns of a route change through the same two calls.
 */
@InternalDtlsApi
public class DtlsMachine(
    private val engine: DtlsEngine,
    private val role: DtlsRole,
    private val local: PeerKey,
    private val peer: PeerKey,
    upper: DatagramMachine,
    bufferFactory: BufferFactory,
    maxDatagramBytes: Int = 1500,
) : PassingLayer(upper) {
    private sealed interface Below {
        /** Nothing said that it can carry anything. */
        data object NotReady : Below

        /** The handshake has begun over the link that says [info] of itself. */
        class Begun(
            val info: LinkInfo,
        ) : Below

        data object Lost : Below
    }

    /** What the upper machine knows of its link. */
    private enum class Above { NotReady, Ready, Lost }

    private enum class Memory { Held, GivenBack }

    private var below: Below = Below.NotReady
    private var above = Above.NotReady
    private var memory = Memory.Held
    private var closing = false

    /** The handshake state as the engine last reported it. */
    public var state: DtlsState = DtlsState.Handshaking
        private set

    /** What to report when the time for the handshake is over ([DtlsEngine.whyUnfinished]). */
    public val whyUnfinished: DtlsEnd.Failed get() = engine.whyUnfinished

    /** See [DtlsEngine.pathMeasured]. */
    public fun pathMeasured(roundTrip: Duration): Unit = engine.pathMeasured(roundTrip)

    private val toWire = ArrayDeque<ReadBuffer>()
    private val scratch: PlatformBuffer = bufferFactory.allocate(maxDatagramBytes.bytes, ByteOrder.BIG_ENDIAN)
    private val inner = SealingOutlet()

    /** Our certificate's fingerprint, for the one the peer's signalling advertises. */
    public val localFingerprint: CertificateFingerprint get() = engine.localFingerprint

    /** The TLS exporter once established (DTLS-SRTP keys), else nothing. */
    public fun exportKeyingMaterial(
        label: String,
        context: ReadBuffer?,
        length: Int,
    ): ReadBuffer? = engine.exportKeyingMaterial(label, context, length)

    /** Starts an orderly close: a close_notify is sent at the next flush. An association that has ended already keeps the end it had. */
    public fun close(now: Nanos) {
        if (closing) return
        closing = true
        when (state) {
            DtlsState.Handshaking, is DtlsState.Established -> take(engine.beginClose(now.toInstant()))
            DtlsEnd.Closed, is DtlsEnd.Failed, is DtlsEnd.LinkLost -> Unit
        }
    }

    /** Frees the core's key material and the scratch memory, unless a lost link did. Call after the host stopped calling. */
    public fun release() {
        if (memory == Memory.GivenBack) return
        memory = Memory.GivenBack
        engine.close()
        scratch.freeNativeMemory()
        while (toWire.isNotEmpty()) toWire.removeFirst().freeIfNeeded()
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        if (below !is Below.Begun || state is DtlsEnd.Failed || d.from != peer || d.on != local) return
        take(engine.onDatagram(d.payload, now.toInstant()))
        tellReady(now)
        deliver(d, now)
    }

    /** Starts the handshake, not after [close]. */
    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) {
        if (on != local || below != Below.NotReady || closing) return
        below = Below.Begun(info)
        take(engine.start(role, now.toInstant()))
    }

    private fun tellReady(now: Nanos) {
        val link = below as? Below.Begun ?: return
        val established = state as? DtlsState.Established ?: return
        if (above != Above.NotReady) return
        above = Above.Ready
        upper.onReady(peer, local, link.info.with(PEER_IDENTITY, PeerIdentity.Proven(established.peerFingerprint)), now)
    }

    private fun tellLost(
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (above == Above.Lost) return
        above = Above.Lost
        upper.onLinkLost(local, why, now)
    }

    private var plaintext = ArrayList<ReadBuffer>()

    private fun take(step: DtlsStep) {
        for (r in step.records) toWire.addLast(r)
        for (d in step.applicationData) plaintext.add(d)
        state = step.state
    }

    /** What [upper] is given of a datagram: its plaintext, with every other fact as it arrived. */
    private val up = Arrived()

    private fun deliver(
        below: Arrived,
        now: Nanos,
    ) {
        if (plaintext.isEmpty()) return
        val batch = plaintext
        plaintext = ArrayList()
        for (d in batch) {
            if (above == Above.Ready) {
                up.relay(below, peer, local, d)
                upper.onDatagram(up, now)
            }
            d.freeIfNeeded()
        }
    }

    /** The latest refusal the link reported for the peer, passed up unchanged; for diagnostics. */
    public var lastRefusal: DatagramRefusal? = null
        private set

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) {
        // A handshake's own datagram comes again when nobody answers it.
        if (above == Above.Ready && from == peer && on == local) upper.onCut(from, on, now)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        if (peer == this.peer && on == local) {
            lastRefusal = why
            if (above == Above.Ready) upper.onPeerRefused(peer, on, why, now)
        }
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (on != local || below == Below.Lost) return
        below = Below.Lost
        // The first end stands: a channel that was closed or had failed stays that.
        if (state == DtlsState.Handshaking || state is DtlsState.Established) state = DtlsEnd.LinkLost(why)
        tellLost(why, now)
        release()
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        if (memory == Memory.GivenBack) return DatagramWake.Idle
        val instant = now.toInstant()
        val due = engine.nextDeadline(instant)
        if (due != null && due <= instant) take(engine.onTimeout(instant))
        var wake = DatagramWake.Idle
        tellReady(now)
        when (val ended = state) {
            DtlsState.Handshaking, is DtlsEnd.LinkLost -> Unit
            is DtlsState.Established -> {
                inner.bind(out, now)
                wake = upper.onFlush(inner, now)
            }
            DtlsEnd.Closed -> tellLost(DatagramRefusal.LinkRefusal.Closed, now)
            is DtlsEnd.Failed -> tellLost(DatagramRefusal.LinkRefusal.Layer(ended), now)
        }
        while (toWire.isNotEmpty()) {
            val record = toWire.first()
            if (out.put(peer, local, record) == Put.Full && !isTooLarge(record, out)) break
            toWire.removeFirst().freeIfNeeded() // put copied it into the host's block
        }
        engine.nextDeadline(instant)?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
        return wake
    }

    /**
     * Whether [record] will never leave: a probe for a larger path may be more than the host has room for in one datagram, and that is "no room"
     * each time. It is lost, as on a path that does not take it, and those behind it go on.
     */
    private fun isTooLarge(
        record: ReadBuffer,
        out: DatagramOutlet,
    ): Boolean = out.maxPayload(peer, local).fold(known = { record.remaining() > it.toIntOrThrow() }, unknown = { false })

    /** What the upper machine writes through: every datagram is sealed into records, which wait for the wire in [toWire]. */
    private inner class SealingOutlet : DatagramOutlet {
        private lateinit var below: DatagramOutlet
        private var now: Nanos = Nanos(0)

        fun bind(
            out: DatagramOutlet,
            at: Nanos,
        ) {
            below = out
            now = at
        }

        private fun roomed(): Boolean = toWire.size < MAX_QUEUED_RECORDS

        override fun buffer(on: PeerKey): WriteBuffer {
            scratch.resetForWrite()
            if (!roomed()) {
                scratch.setLimit(0)
                return scratch
            }
            val room = maxPayload(peer, on).fold({ minOf(it.toIntOrThrow(), scratch.capacity) }, { scratch.capacity })
            scratch.setLimit(room)
            return scratch
        }

        override fun cut(
            to: PeerKey,
            with: SendOptions,
        ): Put {
            val written = scratch.position()
            if (written == 0 || !roomed()) return Put.Full
            scratch.setLimit(written)
            scratch.position(0)
            take(engine.send(scratch, now.toInstant()))
            scratch.resetForWrite()
            return Put.Taken
        }

        override fun put(
            to: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            with: SendOptions,
        ): Put {
            if (!roomed() || payload.remaining() == 0) return Put.Full
            take(engine.send(payload, now.toInstant()))
            return Put.Taken
        }

        override fun maxPayload(
            to: PeerKey,
            on: PeerKey,
        ): PayloadLimit =
            below.maxPayload(peer, local).fold(
                known = { PayloadLimit.of(maxOf(1, it.toIntOrThrow() - RECORD_OVERHEAD_BYTES)) },
                unknown = { PayloadLimit.Unknown },
            )

        override fun pathEpoch(on: PeerKey): PathEpoch = below.pathEpoch(local)

        override fun carries(end: PeerKey): EndCarried = if (end == local) below.carries(local) else EndCarried.NoSuchEnd
    }

    @InternalDtlsApi
    public companion object {
        /** Who is at the other side, by the handshake: what this layer adds to what the link below says of itself. */
        public val PEER_IDENTITY: LinkKey<PeerIdentity> = LinkKey("dtls peer", PeerIdentity.Unproven)

        /** Header, explicit nonce and tag of a DTLS 1.2 AES-GCM record (the largest of the two versions). */
        private const val RECORD_OVERHEAD_BYTES = 37
        private const val MAX_QUEUED_RECORDS = 64
    }
}

private val ORIGIN: Instant = Instant.fromEpochSeconds(0)

internal fun Nanos.toInstant(): Instant = ORIGIN + raw.nanoseconds

internal fun Instant.toNanos(): Nanos = Nanos((this - ORIGIN).inWholeNanoseconds)

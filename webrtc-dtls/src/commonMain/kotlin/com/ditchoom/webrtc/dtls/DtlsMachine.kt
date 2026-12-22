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
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * A DTLS endpoint as a socket [DatagramMachine]: the [DtlsEngine] core between one peer on the datagram link below and an
 * [upper] machine above, which is itself a [DatagramMachine] and sees the decrypted datagrams as datagrams from [peer] to
 * [local]. What the upper machine writes in its flush is sealed into records and sent to [peer].
 *
 * Point to point: a datagram from any other source or to any other local end is dropped. The upper machine is called only
 * while the handshake is [DtlsState.Established]; a failed or closed channel tells it its link is lost.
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
    private val upper: DatagramMachine,
    bufferFactory: BufferFactory,
    maxDatagramBytes: Int = 1500,
) : DatagramMachine {
    private var started = false
    private var closing = false
    private var lost = false

    /** The handshake state as the engine last reported it. */
    public var state: DtlsState = DtlsState.Handshaking
        private set

    /** What to report when the time for the handshake is over ([DtlsEngine.whyUnfinished]). */
    public val whyUnfinished: DtlsFailureReason get() = engine.whyUnfinished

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

    /** Starts an orderly close: a close_notify is sent at the next flush. */
    public fun close(now: Nanos) {
        if (closing) return
        closing = true
        take(engine.beginClose(now.toInstant()))
    }

    /** Frees the core's key material and the scratch memory. Call once, after the host stopped calling. */
    public fun release() {
        engine.close()
        scratch.freeNativeMemory()
        while (toWire.isNotEmpty()) toWire.removeFirst().freeIfNeeded()
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        if (lost || d.from != peer || d.on != local) return
        begin(now)
        if (!started) return // closed before it began
        take(engine.onDatagram(d.payload, now.toInstant()))
        deliver(d, now)
    }

    /** Starts the handshake with the host's first call, whichever it is; not after [close]. */
    private fun begin(now: Nanos) {
        if (started || closing) return
        started = true
        take(engine.start(role, now.toInstant()))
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
            if (state is DtlsState.Established || state is DtlsState.Closed) {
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
        if (from == peer && on == local) upper.onCut(from, on, now)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        if (peer == this.peer && on == local) {
            lastRefusal = why
            upper.onPeerRefused(peer, on, why, now)
        }
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (on != local || lost) return
        lost = true
        upper.onLinkLost(on, why, now)
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val instant = now.toInstant()
        begin(now)
        val due = engine.nextDeadline(instant)
        if (due != null && due <= instant) take(engine.onTimeout(instant))
        var wake = DatagramWake.Idle
        if (state is DtlsState.Failed && !lost) {
            lost = true
            upper.onLinkLost(local, DatagramRefusal.LinkRefusal.Closed, now)
        }
        if (state is DtlsState.Established && !lost) {
            inner.bind(out, now)
            wake = upper.onFlush(inner, now)
        }
        while (toWire.isNotEmpty()) {
            val record = toWire.first()
            if (out.put(peer, local, record) == Put.Full) break
            toWire.removeFirst().freeIfNeeded() // put copied it into the host's block
        }
        engine.nextDeadline(instant)?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
        return wake
    }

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

        override fun buffer(from: PeerKey): WriteBuffer {
            scratch.resetForWrite()
            if (!roomed()) {
                scratch.setLimit(0)
                return scratch
            }
            val room = maxPayload(peer, from).fold({ minOf(it.toIntOrThrow(), scratch.capacity) }, { scratch.capacity })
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
            from: PeerKey,
            payload: ReadBuffer,
            with: SendOptions,
        ): Put {
            if (!roomed() || payload.remaining() == 0) return Put.Full
            take(engine.send(payload, now.toInstant()))
            return Put.Taken
        }

        override fun maxPayload(
            to: PeerKey,
            from: PeerKey,
        ): PayloadLimit =
            below.maxPayload(peer, local).fold(
                known = { PayloadLimit.of(maxOf(1, it.toIntOrThrow() - RECORD_OVERHEAD_BYTES)) },
                unknown = { PayloadLimit.Unknown },
            )

        override fun pathEpoch(from: PeerKey): PathEpoch = below.pathEpoch(local)
    }

    private companion object {
        /** Header, explicit nonce and tag of a DTLS 1.2 AES-GCM record (the largest of the two versions). */
        const val RECORD_OVERHEAD_BYTES = 37
        const val MAX_QUEUED_RECORDS = 64
    }
}

private val ORIGIN: Instant = Instant.fromEpochSeconds(0)

internal fun Nanos.toInstant(): Instant = ORIGIN + raw.nanoseconds

internal fun Instant.toNanos(): Nanos = Nanos((this - ORIGIN).inWholeNanoseconds)

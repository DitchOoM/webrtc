package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.NativeBuffer
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_do_handshake
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_export_srtp_keys
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_feed
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_free
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_handle_timeout
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_local_fingerprint
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_new
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_peer_fingerprint
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_pending
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_read_app
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_set_role
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_shutdown
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_smoke
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_take
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_timeout_us
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_version_negotiated
import com.ditchoom.webrtc.dtls.cinterop.boringssl.bd_write_app
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toCPointer
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
private fun Instant.micros(): Long = epochSeconds * 1_000_000L + nanosecondsOfSecond / 1_000L

// Return codes — mirror the #defines in boringsslssl.def. Byte-count wrappers (bd_read_app/bd_take)
// report "nothing available" as BD_NO_DATA (0) and errors as negatives, so a count can never be
// confused with a status; only bd_do_handshake uses the positive BD_WANT_READ.
private const val BD_OK = 0
private const val BD_NO_DATA = 0
private const val BD_FATAL = -1
private const val BD_CLOSED = -2

// Defensive bound on records drained from one pump. Correct code exits via BD_NO_DATA; this only
// stops a pathological spin from allocating without end (it OOM-killed the box once — never again).
private const val MAX_RECORDS_PER_PUMP = 1024

// BoringSSL protocol-version constants (ssl.h) for the negotiated-version readout.
private const val DTLS1_2_VERSION = 0xfefd
private const val DTLS1_3_VERSION = 0xfefc

// One native staging buffer per engine bridges the FFI edge: BoringSSL's memory BIOs read/write raw
// pointers, while the datagrams that flow through the stack are pooled heap buffers from the injected
// factory. 64 KiB comfortably holds any single DTLS flight (a self-signed P-256 cert is small).
private const val SCRATCH_SIZE = 1 shl 16

/** The BoringSSL libssl link-smoke: a non-zero handle proves `DTLS_method` resolved against buffer-crypto's libcrypto. */
@OptIn(ExperimentalForeignApi::class)
internal fun boringSslProbe(): Long = bd_smoke()

/**
 * The **differential-testing oracle** for W4b: the Kotlin/Native BoringSSL DTLS backend that seeded
 * the [DtlsEngine] seam (W4), now demoted out of the published klib into `linuxTest` only. It owns one
 * `SSL` + memory-BIO pair through the `bd_*` inline-C wrappers, caller-clocked via the injected
 * `current_time_cb` (see boringsslssl.def), and presents the **same** sans-io surface as [DtlsEngine]
 * so the very same driver loop can put our pure-Kotlin engine on one side and BoringSSL on the other.
 * A green differential proves our engine interoperates with an independent, battle-tested stack — not
 * just a mirror of its own bugs (the self-loopback gap the owner called out).
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalTime::class)
internal class BoringSslDtlsEngine(
    private val config: DtlsConfig,
    // Overrides the derived (EC)DHE group list (BoringSSL's `SSL_CTX_set1_groups_list`, most-preferred
    // first). The default derivation pins the single group under test so no HRR arises; a differential that
    // WANTS a HelloRetryRequest passes an override (e.g. "X25519" while our client key-shares P-256, or
    // "P-256:X25519" for a BoringSSL client that key-shares P-256 but offers both), forcing the retry.
    private val groupsListOverride: String? = null,
) {
    // Pin BoringSSL's (EC)DHE group list to the group under test so a 1.3 handshake needs no HRR: the 1.2
    // lane stays P-256 (its only group), the 1.3 lane follows config.keyExchangeGroup — so BoringSSL as
    // client offers exactly that key_share, and as server it is constrained to our client's single group.
    private fun groupsList(): String =
        groupsListOverride ?: when {
            !config.enableDtls13 -> "P-256"
            config.keyExchangeGroup == KeyExchangeGroup.X25519 -> "X25519"
            else -> "P-256"
        }

    // cinterop maps the def's `const char *groups` to a Kotlin String? and marshals it, so pass it directly.
    private val engine =
        bd_new(if (config.enableDtls13) 1 else 0, groupsList())
            ?: throw DtlsException(
                DtlsEnd.Failed.Here.Threw(IllegalStateException("bd_new failed — BoringSSL SSL_CTX/cert init")),
            )

    // Native FFI staging buffer (freed in close()), used ONLY as a fallback when a datagram is a
    // GC-heap buffer with no stable native address. Native buffers (a pooled native factory — the
    // production hot path, directive #6) pass their own address straight to BoringSSL, no staging.
    private val scratch: NativeBuffer
    private val scratchPtr: CPointer<UByteVar>

    private var closed = false
    private var started = false
    private var handshakeDone = false
    private var terminal: DtlsState? = null
    private var establishedState: DtlsState.Established? = null

    val localFingerprint: CertificateFingerprint

    // bd_new above already allocated the SSL_CTX/SSL/cert. If any remaining native setup throws (a
    // scratch OOM, or a fingerprint digest failure), close() is never reachable — the object never
    // finishes constructing — so free the engine (and any scratch) here rather than leak it.
    init {
        var stagingBuffer: NativeBuffer? = null
        try {
            val s = NativeBuffer.allocate(SCRATCH_SIZE, ByteOrder.BIG_ENDIAN)
            stagingBuffer = s
            scratch = s
            scratchPtr = s.nativeAddress.toCPointer()!!
            localFingerprint =
                memScoped {
                    val out = allocArray<UByteVar>(32)
                    val n = bd_local_fingerprint(engine, out)
                    if (n != 32) throw DtlsException(DtlsEnd.Failed.Here.Threw(IllegalStateException("local fingerprint digest failed")))
                    CertificateFingerprint.ofHex(hex(out, 32))
                }
        } catch (t: Throwable) {
            stagingBuffer?.close()
            bd_free(engine)
            throw t
        }
    }

    fun start(
        role: DtlsRole,
        now: Instant,
    ): DtlsStep {
        val nowMicros = now.micros()
        // Idempotent: a second start() must not re-enter SSL_set_connect_state on a live handshake.
        if (!started) {
            started = true
            bd_set_role(engine, if (role == DtlsRole.Client) 1 else 0)
        }
        return pump(nowMicros)
    }

    fun onDatagram(
        record: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        val nowMicros = now.micros()
        requireStarted()
        terminal?.let { return DtlsStep(emptyList(), emptyList(), it) }
        feed(record)
        return pump(nowMicros)
    }

    fun onTimeout(now: Instant): DtlsStep {
        val nowMicros = now.micros()
        requireStarted()
        terminal?.let { return DtlsStep(emptyList(), emptyList(), it) }
        bd_handle_timeout(engine, nowMicros)
        return pump(nowMicros)
    }

    fun send(
        applicationData: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        val nowMicros = now.micros()
        requireStarted()
        terminal?.let { return DtlsStep(emptyList(), emptyList(), it) }
        val len = applicationData.limit() - applicationData.position()
        if (len <= 0) return DtlsStep(collectRecords(), emptyList(), stateNow())
        val r = bd_write_app(engine, inputPointer(applicationData), len, nowMicros)
        if (r < 0) return failWith(DtlsEnd.Failed.Peer.NotAgreed.NothingFits)
        return DtlsStep(collectRecords(), emptyList(), stateNow())
    }

    fun beginClose(now: Instant): DtlsStep {
        if (closed || terminal is DtlsEnd.Closed) {
            return DtlsStep(emptyList(), emptyList(), DtlsEnd.Closed)
        }
        bd_shutdown(engine, now.micros())
        val records = collectRecords()
        terminal = DtlsEnd.Closed
        return DtlsStep(records, emptyList(), DtlsEnd.Closed)
    }

    fun nextDeadline(now: Instant): Instant? {
        if (!started || terminal != null) return null
        val us = bd_timeout_us(engine, now.micros())
        return if (us < 0) null else now + us.microseconds
    }

    fun close() {
        if (closed) return
        closed = true
        bd_free(engine)
        scratch.close()
    }

    /**
     * Export the DTLS-SRTP keying material (RFC 5764 label `"EXTRACTOR-dtls_srtp"`, no context) via
     * `SSL_export_keying_material` — the oracle side of the exporter differential. Returns [length] bytes;
     * throws on a BoringSSL failure. Both peers derive identical material, so this must byte-match our
     * engine's `exportKeyingMaterial("EXTRACTOR-dtls_srtp", null, length)`.
     */
    fun exportSrtpKeys(length: Int): ReadBuffer =
        memScoped {
            val out = allocArray<UByteVar>(length)
            if (bd_export_srtp_keys(engine, out, length) != BD_OK) {
                throw DtlsException(DtlsEnd.Failed.Here.Threw(IllegalStateException("bd_export_srtp_keys failed")))
            }
            val buf = config.bufferFactory.allocate(length.bytes)
            for (i in 0 until length) buf.writeByte(out[i].toByte())
            buf.resetForRead()
            buf
        }

    // ── internals ────────────────────────────────────────────────────────────────────────────────

    // Driving libssl before a role is adopted would enter SSL_do_handshake with neither connect nor
    // accept state set — a caller contract violation (API misuse), not a peer/protocol failure, so it
    // is an IllegalStateException rather than a typed DtlsEnd.Failed (DESIGN §3).
    private fun requireStarted() {
        check(started) { "BoringSslDtlsEngine.start(role, now) must be called before driving the engine" }
    }

    /** Advance the handshake / drain application data, then collect outbound records + current state. */
    private fun pump(nowMicros: Long): DtlsStep {
        terminal?.let { return DtlsStep(emptyList(), emptyList(), it) }
        var appData: MutableList<ReadBuffer>? = null

        if (!handshakeDone) {
            when (bd_do_handshake(engine, nowMicros)) {
                BD_OK -> handshakeDone = true
                BD_FATAL -> return failWith(DtlsEnd.Failed.Peer.NotAgreed.NothingFits)
                else -> Unit // BD_WANT_READ: still handshaking
            }
        }

        if (handshakeDone) {
            var drained = 0
            while (drained++ < MAX_RECORDS_PER_PUMP) {
                // Probe into the scratch first: SSL_read needs a destination to report availability,
                // and allocating a pooled buffer per probe would churn one away on every empty poll.
                val n = bd_read_app(engine, scratchPtr, config.maxDatagramSize, nowMicros)
                if (n == BD_NO_DATA) break // nothing buffered — the common exit
                if (n == BD_CLOSED) {
                    terminal = DtlsEnd.Closed
                    return DtlsStep(collectRecords(), appData ?: emptyList(), DtlsEnd.Closed)
                }
                if (n < 0) {
                    // BD_FATAL on the read path is a genuine record-layer break (a fatal alert or a
                    // decrypt failure past tolerance) — NOT a droppable bad datagram, which SSL_read
                    // reports as BD_NO_DATA. Surface it as Failed so a dead transport can never keep
                    // masquerading as Established; deliver whatever was legitimately decrypted first.
                    return DtlsStep(emptyList(), appData ?: emptyList(), failReasonState(DtlsEnd.Failed.Peer.NotAgreed.NothingFits))
                }
                (appData ?: mutableListOf<ReadBuffer>().also { appData = it }).add(copyOutOfScratch(n))
            }
        }

        return DtlsStep(collectRecords(), appData ?: emptyList(), stateNow())
    }

    private fun stateNow(): DtlsState {
        terminal?.let { return it }
        if (!handshakeDone) return DtlsState.Handshaking
        establishedState?.let { return it }
        val fp = readPeerFingerprint() ?: return failReasonState(DtlsEnd.Failed.Peer.Unverified.NoCertificate)
        val version =
            when (bd_version_negotiated(engine)) {
                DTLS1_2_VERSION -> DtlsVersion.Dtls12
                DTLS1_3_VERSION -> DtlsVersion.Dtls13
                else -> DtlsVersion.Unknown
            }
        return DtlsState.Established(fp, version).also { establishedState = it }
    }

    private fun failWith(reason: DtlsEnd.Failed): DtlsStep = DtlsStep(emptyList(), emptyList(), failReasonState(reason))

    private fun failReasonState(reason: DtlsEnd.Failed): DtlsEnd.Failed = reason.also { terminal = it }

    private fun feed(record: ReadBuffer) {
        val len = record.limit() - record.position()
        if (len > 0) bd_feed(engine, inputPointer(record), len)
    }

    /**
     * A native pointer to [buf]'s readable region. Fast path: a native-backed buffer (e.g. a pooled
     * native factory) hands BoringSSL its own address directly — no copy. Slow path: a GC-heap buffer
     * (managed/Default) has no stable native address, so its bytes are staged into [scratch] first.
     */
    private fun inputPointer(buf: ReadBuffer): CPointer<UByteVar> {
        val access = buf.nativeMemoryAccess
        if (access != null) return (access.nativeAddress + buf.position()).toCPointer()!!
        // Slow path: a GC-heap buffer must be staged through the fixed scratch. A datagram larger than
        // scratch cannot be staged in one shot, and passing its full length on to BoringSSL would read
        // past the buffer's end — bound it here (native-backed buffers take the copy-free path above and
        // have no such limit). DTLS records self-delimit well under 64 KiB, so this never bites the stack.
        val len = buf.limit() - buf.position()
        require(len <= SCRATCH_SIZE) {
            "heap datagram of $len B exceeds the $SCRATCH_SIZE B FFI staging bound — pass a native-backed buffer"
        }
        val save = buf.position()
        scratch.resetForWrite()
        scratch.write(buf)
        buf.position(save) // don't disturb the caller's buffer
        return scratchPtr
    }

    /** Copy [n] bytes sitting in [scratch] out into a fresh buffer from the injected factory. */
    private fun copyOutOfScratch(n: Int): ReadBuffer = finish(config.bufferFactory.allocate(n.bytes), native = false, n = n)

    /**
     * Finalize an output buffer just filled with [n] bytes. Fast path (buffer is native): the bytes
     * were read straight into it — just frame [0, n). Slow path (heap): copy them out of [scratch].
     */
    private fun finish(
        out: PlatformBuffer,
        native: Boolean,
        n: Int,
    ): ReadBuffer {
        if (native) {
            out.position(0)
            out.setLimit(n)
        } else {
            scratch.position(0)
            scratch.setLimit(n)
            out.write(scratch)
            out.resetForRead()
        }
        return out
    }

    private fun collectRecords(): List<ReadBuffer> {
        var records: MutableList<ReadBuffer>? = null
        var drained = 0
        while (drained++ < MAX_RECORDS_PER_PUMP) {
            val pending = bd_pending(engine)
            if (pending <= 0) break
            val size = minOf(pending, SCRATCH_SIZE)
            val out = config.bufferFactory.allocate(size.bytes)
            val native = out.nativeMemoryAccess
            val n =
                if (native != null) {
                    bd_take(engine, native.nativeAddress.toCPointer()!!, size)
                } else {
                    bd_take(engine, scratchPtr, size)
                }
            if (n <= 0) break
            (records ?: mutableListOf<ReadBuffer>().also { records = it }).add(finish(out, native != null, n))
        }
        return records ?: emptyList()
    }

    private fun readPeerFingerprint(): CertificateFingerprint? =
        memScoped {
            val out = allocArray<UByteVar>(32)
            if (bd_peer_fingerprint(engine, out) != 32) return@memScoped null
            CertificateFingerprint.ofHex(hex(out, 32))
        }
}

@OptIn(ExperimentalForeignApi::class)
private fun hex(
    bytes: CArrayPointer<UByteVar>,
    len: Int,
): String {
    val sb = StringBuilder(len * 2)
    val digits = "0123456789abcdef"
    for (i in 0 until len) {
        val b = bytes[i].toInt() and 0xFF
        sb.append(digits[b ushr 4])
        sb.append(digits[b and 0x0F])
    }
    return sb.toString()
}

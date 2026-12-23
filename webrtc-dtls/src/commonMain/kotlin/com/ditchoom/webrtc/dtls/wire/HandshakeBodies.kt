package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import kotlin.jvm.JvmInline

/** A TLS cipher suite code point (RFC 8446 / RFC 8422). */
@JvmInline
internal value class CipherSuiteId(
    val value: Int,
) {
    companion object {
        val TlsEcdheEcdsaAes128GcmSha256 = CipherSuiteId(0xC02B) // DTLS 1.2 WebRTC default
        val TlsAes128GcmSha256 = CipherSuiteId(0x1301) // DTLS 1.3
        val TlsAes256GcmSha384 = CipherSuiteId(0x1302) // DTLS 1.3
        val TlsChacha20Poly1305Sha256 = CipherSuiteId(0x1303) // DTLS 1.3
    }
}

/** The 32-byte `Random` (RFC 5246 §7.4.1.2): 4-byte `gmt_unix_time` ‖ 28 random bytes. */
internal const val RANDOM_BYTES = 32

/**
 * ClientHello body (RFC 6347 §4.2 + RFC 5246 §7.4.1.2). The DTLS `cookie` vector sits between
 * `session_id` and `cipher_suites`; an initial ClientHello carries an empty cookie, the retransmit after
 * a HelloVerifyRequest echoes the server's cookie.
 */
internal class ClientHello(
    val version: ProtocolVersion,
    val random: ReadBuffer,
    val sessionId: ReadBuffer,
    val cookie: ReadBuffer,
    val cipherSuites: List<CipherSuiteId>,
    val extensions: List<Extension>,
) {
    fun bodyInto(dest: WriteBuffer) {
        dest.writeShort(version.value.toShort())
        dest.writeView(random)
        writeU8Vector(dest, sessionId)
        writeU8Vector(dest, cookie)
        dest.writeShort((cipherSuites.size * 2).toShort())
        for (c in cipherSuites) dest.writeShort(c.value.toShort())
        dest.writeByte(1) // compression methods length
        dest.writeByte(0) // null compression
        Extension.encodeList(dest, extensions)
    }

    /** Give back every reference this decode took. **Decoded only** — see [releaseDecodedViews]. */
    fun releaseViews() {
        random.freeIfNeeded()
        sessionId.freeIfNeeded()
        cookie.freeIfNeeded()
        extensions.releaseDecodedViews()
    }

    companion object {
        /**
         * The hello in [body] with the server's [cookie] in place of none, and otherwise byte for byte the same (RFC 6347 section 4.2.1).
         * [body] is one of ours: it has neither a session id nor a cookie.
         */
        fun withCookie(
            body: ReadBuffer,
            cookie: ReadBuffer,
            factory: BufferFactory,
        ): ReadBuffer {
            val beforeCookie = 2 + RANDOM_BYTES + 1
            val out = factory.allocate((body.remaining() + cookie.remaining()).bytes, ByteOrder.BIG_ENDIAN)
            for (i in 0 until beforeCookie) out.writeByte(body.u8(i).toByte())
            writeU8Vector(out, cookie)
            for (i in beforeCookie + 1 until body.remaining()) out.writeByte(body.u8(i).toByte())
            out.resetForRead()
            return out
        }

        /** The random of the hello in [body]. */
        fun randomOf(
            body: ReadBuffer,
            factory: BufferFactory,
        ): ReadBuffer {
            val view = body.sliceOf(2, 2 + RANDOM_BYTES)
            return try {
                copyOf(view, factory)
            } finally {
                view.freeIfNeeded()
            }
        }

        /** Whether [body] parses and has the one legacy version that both DTLS 1.2 and 1.3 put here. */
        fun isWellFormed(body: ReadBuffer): Boolean {
            val hello = parse(body) ?: return false
            hello.releaseViews()
            return hello.version == ProtocolVersion.Dtls12
        }

        /**
         * The whole body is parsed inside a [ViewLedger] so that **every** reject path gives back the
         * views taken before it. A ClientHello is the first thing an unauthenticated peer can send, so a
         * `return null` on top of three live slices is a chunk pinned per malformed datagram.
         */
        fun parse(body: ReadBuffer): ClientHello? =
            ViewLedger().use { taken ->
                val n = body.remaining()
                var off = 0
                if (off + 2 + RANDOM_BYTES > n) return@use null
                val version = ProtocolVersion(body.u16(off))
                off += 2
                val random = taken.add(body.sliceOf(off, off + RANDOM_BYTES))
                off += RANDOM_BYTES
                val sid = taken.addVector(readU8Vector(body, off, n)) ?: return@use null
                off = sid.second
                val cookie = taken.addVector(readU8Vector(body, off, n)) ?: return@use null
                off = cookie.second
                if (off + 2 > n) return@use null
                val csLen = body.u16(off)
                off += 2
                if (csLen % 2 != 0 || off + csLen > n) return@use null
                val suites = ArrayList<CipherSuiteId>(csLen / 2)
                repeat(csLen / 2) {
                    suites += CipherSuiteId(body.u16(off))
                    off += 2
                }
                if (off + 1 > n) return@use null
                val compLen = body.u8(off)
                off += 1 + compLen
                if (off > n) return@use null
                val exts = taken.addAll(Extension.decodeList(body, off, n)) ?: return@use null
                taken.keep()
                ClientHello(version, random, sid.first, cookie.first, suites, exts)
            }
    }
}

/** HelloVerifyRequest body (RFC 6347 §4.2.1): the stateless-cookie challenge. */
internal class HelloVerifyRequest(
    val version: ProtocolVersion,
    val cookie: ReadBuffer,
) {
    fun bodyInto(dest: WriteBuffer) {
        dest.writeShort(version.value.toShort())
        writeU8Vector(dest, cookie)
    }

    /** Give back every reference this decode took. **Decoded only** — see [releaseDecodedViews]. */
    fun releaseViews() {
        cookie.freeIfNeeded()
    }

    companion object {
        fun parse(body: ReadBuffer): HelloVerifyRequest? {
            val n = body.remaining()
            if (n < 3) return null
            val version = ProtocolVersion(body.u16(0))
            val cookie = readU8Vector(body, 2, n) ?: return null
            if (cookie.second != n) {
                cookie.first.freeIfNeeded()
                return null
            }
            return HelloVerifyRequest(version, cookie.first)
        }
    }
}

/** ServerHello body (RFC 5246 §7.4.1.3). One negotiated cipher suite; DTLS 1.3 hides the real version in `supported_versions`. */
internal class ServerHello(
    val version: ProtocolVersion,
    val random: ReadBuffer,
    val sessionId: ReadBuffer,
    val cipherSuite: CipherSuiteId,
    val extensions: List<Extension>,
) {
    fun bodyInto(dest: WriteBuffer) {
        dest.writeShort(version.value.toShort())
        dest.writeView(random)
        writeU8Vector(dest, sessionId)
        dest.writeShort(cipherSuite.value.toShort())
        dest.writeByte(0) // null compression
        Extension.encodeList(dest, extensions)
    }

    /** Give back every reference this decode took. **Decoded only** — see [releaseDecodedViews]. */
    fun releaseViews() {
        random.freeIfNeeded()
        sessionId.freeIfNeeded()
        extensions.releaseDecodedViews()
    }

    companion object {
        /** Whether [body] parses and has the one legacy version that both DTLS 1.2 and 1.3 put here. */
        fun isWellFormed(body: ReadBuffer): Boolean {
            val hello = parse(body) ?: return false
            hello.releaseViews()
            return hello.version == ProtocolVersion.Dtls12
        }

        fun parse(body: ReadBuffer): ServerHello? =
            ViewLedger().use { taken ->
                val n = body.remaining()
                var off = 0
                if (off + 2 + RANDOM_BYTES > n) return@use null
                val version = ProtocolVersion(body.u16(off))
                off += 2
                val random = taken.add(body.sliceOf(off, off + RANDOM_BYTES))
                off += RANDOM_BYTES
                val sid = taken.addVector(readU8Vector(body, off, n)) ?: return@use null
                off = sid.second
                if (off + 3 > n) return@use null
                val suite = CipherSuiteId(body.u16(off))
                off += 2
                if (body.u8(off) != 0) return@use null // compression: we offer none
                off += 1
                val exts = taken.addAll(Extension.decodeList(body, off, n)) ?: return@use null
                taken.keep()
                ServerHello(version, random, sid.first, suite, exts)
            }
    }
}

/**
 * Certificate body (RFC 5246 §7.4.2) — a `certificate_list` of DER certs, each a `uint24`-prefixed
 * opaque, the whole list `uint24`-prefixed. WebRTC sends exactly one self-signed cert (no chain).
 */
internal class CertificateMessage(
    val certificates: List<ReadBuffer>,
) {
    fun bodyInto(dest: WriteBuffer) {
        val total = certificates.sumOf { 3 + it.remaining() }
        dest.writeU24(total)
        for (c in certificates) {
            dest.writeU24(c.remaining())
            dest.writeView(c)
        }
    }

    /** Give back every reference this decode took. **Decoded only** — see [releaseDecodedViews]. */
    fun releaseViews() {
        for (c in certificates) c.freeIfNeeded()
    }

    companion object {
        fun parse(body: ReadBuffer): CertificateMessage? =
            ViewLedger().use { taken ->
                val n = body.remaining()
                if (n < 3) return@use null
                val total = body.u24(0)
                var off = 3
                if (off + total > n) return@use null
                val end = off + total
                val certs = ArrayList<ReadBuffer>(1)
                while (off < end) {
                    if (off + 3 > end) return@use null
                    val len = body.u24(off)
                    off += 3
                    if (off + len > end) return@use null
                    certs += taken.add(body.sliceOf(off, off + len))
                    off += len
                }
                taken.keep()
                CertificateMessage(certs)
            }
    }
}

/**
 * The ephemeral ECDH parameters + signature of a ServerKeyExchange (RFC 8422 §5.4), for a `named_curve`
 * of `secp256r1`. [signedParams] is the `curve_type ‖ namedcurve ‖ point` blob the server signs over
 * (prefixed by both randoms) — retained so the client can verify the signature without re-serializing.
 */
internal class ServerKeyExchange(
    val curve: NamedGroup,
    val publicPoint: ReadBuffer,
    val signatureScheme: SignatureSchemeId,
    val signature: ReadBuffer,
) {
    fun bodyInto(dest: WriteBuffer) {
        dest.writeByte(NAMED_CURVE.toByte()) // ECCurveType.named_curve
        dest.writeShort(curve.value.toShort())
        writeU8Vector(dest, publicPoint)
        dest.writeShort(signatureScheme.value.toShort())
        dest.writeShort(signature.remaining().toShort())
        dest.writeView(signature)
    }

    /** The bytes covered by the signature: `curve_type ‖ namedcurve ‖ point_len ‖ point` (params only). */
    fun serverEcdhParamsInto(dest: WriteBuffer) {
        dest.writeByte(NAMED_CURVE.toByte())
        dest.writeShort(curve.value.toShort())
        writeU8Vector(dest, publicPoint)
    }

    /** Give back every reference this decode took. **Decoded only** — see [releaseDecodedViews]. */
    fun releaseViews() {
        publicPoint.freeIfNeeded()
        signature.freeIfNeeded()
    }

    companion object {
        private const val NAMED_CURVE = 3

        fun parse(body: ReadBuffer): ServerKeyExchange? =
            ViewLedger().use { taken ->
                val n = body.remaining()
                if (n < 4 || body.u8(0) != NAMED_CURVE) return@use null
                val curve = NamedGroup(body.u16(1))
                val point = taken.addVector(readU8Vector(body, 3, n)) ?: return@use null
                var off = point.second
                if (off + 4 > n) return@use null
                val scheme = SignatureSchemeId(body.u16(off))
                off += 2
                val sigLen = body.u16(off)
                off += 2
                if (off + sigLen > n) return@use null
                val signature = taken.add(body.sliceOf(off, off + sigLen))
                taken.keep()
                ServerKeyExchange(curve, point.first, scheme, signature)
            }
    }
}

/** CertificateRequest (RFC 5246 section 7.4.4). What it asks for is not read: there is one certificate and it is sent. */
internal object CertificateRequest {
    /** Certificate types, signature algorithms and authorities, each a list with its length before it, and nothing after them. */
    fun isWellFormed(body: ReadBuffer): Boolean {
        val n = body.remaining()
        if (n < 1) return false
        val algorithms = 1 + body.u8(0)
        if (algorithms + 2 > n) return false
        val authorities = algorithms + 2 + body.u16(algorithms)
        return authorities + 2 <= n && authorities + 2 + body.u16(authorities) == n
    }
}

/** ClientKeyExchange for ECDHE (RFC 8422 §5.7): just the client's ephemeral public point. */
internal class ClientKeyExchange(
    val publicPoint: ReadBuffer,
) {
    fun bodyInto(dest: WriteBuffer) = writeU8Vector(dest, publicPoint)

    /** Give back every reference this decode took. **Decoded only** — see [releaseDecodedViews]. */
    fun releaseViews() {
        publicPoint.freeIfNeeded()
    }

    companion object {
        fun parse(body: ReadBuffer): ClientKeyExchange? =
            ViewLedger().use { taken ->
                val n = body.remaining()
                val point = taken.addVector(readU8Vector(body, 0, n)) ?: return@use null
                if (point.second != n) return@use null
                taken.keep()
                ClientKeyExchange(point.first)
            }
    }
}

/** CertificateVerify (RFC 5246 §7.4.8): the signature over the handshake transcript. */
internal class CertificateVerify(
    val signatureScheme: SignatureSchemeId,
    val signature: ReadBuffer,
) {
    fun bodyInto(dest: WriteBuffer) {
        dest.writeShort(signatureScheme.value.toShort())
        dest.writeShort(signature.remaining().toShort())
        dest.writeView(signature)
    }

    /** Give back every reference this decode took. **Decoded only** — see [releaseDecodedViews]. */
    fun releaseViews() {
        signature.freeIfNeeded()
    }

    companion object {
        fun parse(body: ReadBuffer): CertificateVerify? {
            val n = body.remaining()
            if (n < 4) return null
            val scheme = SignatureSchemeId(body.u16(0))
            val sigLen = body.u16(2)
            // Checked before the slice is taken, so this reject has nothing to give back.
            if (4 + sigLen != n) return null
            return CertificateVerify(scheme, body.sliceOf(4, n))
        }
    }
}

// ── length-prefixed opaque vector helpers ────────────────────────────────────────────────────────

/** Writes a `uint8`-length-prefixed opaque vector (session_id, cookie, ECPoint). */
internal fun writeU8Vector(
    dest: WriteBuffer,
    bytes: ReadBuffer,
) {
    dest.writeByte(bytes.remaining().toByte())
    dest.writeView(bytes)
}

/**
 * Reads a `uint8`-length-prefixed opaque vector at [off] within `[0, n)`. Returns the zero-copy value
 * view and the offset just past it, or null on overrun. Never throws.
 */
internal fun readU8Vector(
    body: ReadBuffer,
    off: Int,
    n: Int,
): Pair<ReadBuffer, Int>? {
    if (off + 1 > n) return null
    val len = body.u8(off)
    val start = off + 1
    val end = start + len
    if (end > n) return null
    return body.sliceOf(start, end) to end
}

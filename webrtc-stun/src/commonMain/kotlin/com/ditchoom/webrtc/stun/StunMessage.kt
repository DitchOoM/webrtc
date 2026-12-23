package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.crc32
import com.ditchoom.buffer.crypto.HMAC_SHA1_BYTES
import com.ditchoom.buffer.crypto.HMAC_SHA256_BYTES
import com.ditchoom.buffer.crypto.HmacSha1Mac
import com.ditchoom.buffer.crypto.HmacSha256Mac
import com.ditchoom.buffer.crypto.constantTimeEquals
import com.ditchoom.buffer.writeUShort
import com.ditchoom.webrtc.stun.StunDecodeResult.Reject
import com.ditchoom.webrtc.stun.StunDecodeResult.Success

/**
 * A decoded or hand-built STUN message (RFC 8489 §5): a [StunHeader] and its ordered [attributes].
 * The TLV attribute layer is hand-written — STUN's 4-byte value padding and the MESSAGE-INTEGRITY /
 * FINGERPRINT computations (which cover byte ranges with a rewritten length field) are outside what
 * the declarative codec expresses — while the 20-byte header rides the KSP-generated [StunHeaderCodec].
 *
 * Decoding is zero-copy: every attribute [value][RawAttribute.value] is a slice over [source], so a
 * decoded message must not outlive that datagram's scope. [verifyMessageIntegrity] / [verifyFingerprint]
 * read those same bytes in place. Build outgoing messages with [StunMessageBuilder].
 */
@InternalStunApi
public class StunMessage internal constructor(
    public val header: StunHeader,
    public val attributes: List<RawAttribute>,
    private val source: ReadBuffer?,
    private val sourceStart: Int,
    private val messageIntegrityOffset: Int?,
    private val messageIntegritySha256Offset: Int?,
    private val fingerprintOffset: Int?,
) {
    public val messageType: StunMessageType get() = header.messageType
    public val transactionId: TransactionId get() = header.transactionId

    /**
     * Give back every buffer reference **decoding this message took** — and nothing else. Call it once the
     * last reader of the message is done, before the datagram's own owner releases it.
     *
     * ## What this is, and what it is emphatically not
     *
     * It does **not** free the datagram. [decode] is zero-copy: each attribute is a slice over the
     * received buffer, and on a pooled one `slice()` is `addRef()`. So decoding a message with N
     * attributes takes **2N references** against the chunk — one for each attribute's padded span and one
     * for the `value` view its constructor derives. The datagram's owner returns exactly **one**
     * reference, under the last-reader rule. Without this, the arithmetic never closes and the chunk
     * never returns to the pool no matter how disciplined that owner is.
     *
     * That is a real, measured gap and not a theoretical one: a full session created 23 chunks and got
     * **0** back, while every buffer-level leak assertion passed — because `PooledBuffer` marks itself
     * freed on the first `freeNativeMemory()` regardless of refcount, so the pin is invisible to
     * everything except the pool's own counters.
     *
     * ## Why it is safe on every configuration
     *
     * Releasing a borrow only returns the reference that borrow took. On a **pooled** parent it
     * decrements; on a plain native buffer `NativeBufferSlice.freeNativeMemory()` is a documented no-op,
     * so a non-pooled path pays nothing and behaves exactly as before. Either way the datagram itself is
     * still freed exactly once, by whoever owns it.
     *
     * ## The one rule for callers
     *
     * A borrow must not outlive this call. Every typed interpreter here reads into a value type — a
     * `String`, a `TransportAddress`, a `Long` — so nothing a caller keeps points back into the message.
     * Do not stash a `RawAttribute` (or its `value`) past the release.
     */
    public fun release() {
        for (attribute in attributes) attribute.releaseViews()
    }

    /** The first attribute of [type], or null if absent. */
    public fun firstOrNull(type: StunAttributeType): RawAttribute? = attributes.firstOrNull { it.type == type }

    /**
     * The attributes actually covered by MESSAGE-INTEGRITY — those **before** it on the wire — or null
     * if there is no MESSAGE-INTEGRITY attribute. RFC 8489 §14.5 requires a receiver to ignore every
     * attribute that follows MESSAGE-INTEGRITY (except MESSAGE-INTEGRITY-SHA256 / FINGERPRINT), because
     * only the preceding bytes are authenticated: a MITM can splice attributes after a valid MI and
     * recompute the (unkeyed) FINGERPRINT, and both checks still pass. After a successful
     * [verifyMessageIntegrity], trust only these — never the raw [attributes] tail.
     */
    public fun attributesCoveredByMessageIntegrity(): List<RawAttribute>? {
        val idx = attributes.indexOfFirst { it.type == StunAttributeType.MessageIntegrity }
        return if (idx < 0) null else attributes.subList(0, idx)
    }

    /**
     * The comprehension-required attribute types present that are not in [recognized] (RFC 8489 §6.3):
     * a receiver that hits any of these must reply 420 with UNKNOWN-ATTRIBUTES listing them. Drives
     * that response at the ICE/TURN layer.
     */
    public fun unknownComprehensionRequired(recognized: Set<StunAttributeType>): List<StunAttributeType> =
        attributes
            .asSequence()
            .map { it.type }
            .filter { it.isComprehensionRequired && it !in recognized }
            .distinct()
            .toList()

    /**
     * Recomputes FINGERPRINT (RFC 8489 §14.7) over the decoded bytes and compares it to the value on
     * the wire. Returns false if there is no FINGERPRINT attribute or this message was not decoded
     * from a buffer. CRC-32 of the message up to the attribute, XOR 0x5354554E.
     */
    public fun verifyFingerprint(): Boolean {
        val src = source ?: return false
        val fpAt = fingerprintOffset ?: return false
        // A conforming FINGERPRINT value is exactly 4 bytes; a malformed short length would make the
        // fixed-size read below run off the datagram (Jazzer regression). Reject rather than throw.
        if (src.u16be(fpAt + TYPE_FIELD_BYTES) != UINT_BYTES) return false
        val computed = src.crc32(sourceStart, fpAt - sourceStart) xor FINGERPRINT_XOR
        return computed == src.u32be(fpAt + TLV_HEADER_BYTES)
    }

    /** Whether this message has a FINGERPRINT and is not what it was made of. Without one, nothing tells. */
    public fun isDamaged(): Boolean = fingerprintOffset != null && !verifyFingerprint()

    /**
     * Recomputes MESSAGE-INTEGRITY (RFC 8489 §14.5) with [key] and compares it to the value on the
     * wire. Returns false if there is no MESSAGE-INTEGRITY attribute or this message was not decoded.
     *
     * HMAC-SHA1 over the message up to (excluding) the attribute, but with the header length field
     * **rewritten** to cover through the MESSAGE-INTEGRITY attribute (so a trailing FINGERPRINT does
     * not perturb it). Fed to the MAC in three slices — no mutation of the datagram, no full copy.
     */
    public fun verifyMessageIntegrity(
        key: ReadBuffer,
        factory: BufferFactory = BufferFactory.Default,
    ): Boolean {
        val src = source ?: return false
        val miAt = messageIntegrityOffset ?: return false
        // A conforming MESSAGE-INTEGRITY value is exactly 20 bytes (HMAC-SHA1); a malformed short
        // length would make the 20-byte compare below run off the datagram (Jazzer regression).
        if (src.u16be(miAt + TYPE_FIELD_BYTES) != HMAC_SHA1_BYTES) return false
        val out = factory.allocate(HMAC_SHA1_BYTES.bytes, ByteOrder.BIG_ENDIAN)
        val mac = HmacSha1Mac(key)
        feedIntegrityPrefix(src, miAt, TLV_HEADER_BYTES + HMAC_SHA1_BYTES, out) { mac.update(it) }
        mac.doFinalInto(out)
        out.resetForRead()
        // Both of these are scratch this call created — the computed MAC from [factory], and a view over
        // the datagram for the on-wire value. Neither is released by anyone else, and on a pooled buffer
        // the view is a reference against the chunk, so the comparison used to cost the caller two
        // permanent pins per authenticated check. Compare, then give both back.
        val onWire = src.sliceOf(miAt + TLV_HEADER_BYTES, miAt + TLV_HEADER_BYTES + HMAC_SHA1_BYTES)
        return try {
            out.constantTimeEquals(onWire)
        } finally {
            onWire.releaseIfOwnable()
            out.releaseIfOwnable()
        }
    }

    /**
     * Recomputes MESSAGE-INTEGRITY-SHA256 (RFC 8489 §14.6) with [key] and compares it to the value on
     * the wire, constant-time. Returns false if absent or not decoded. HMAC-SHA256 over the same
     * length-rewritten prefix as [verifyMessageIntegrity]; the on-wire value may be **truncated** to a
     * multiple of 4 in 16..32 bytes (RFC 8489 §14.6), so only the declared prefix of the MAC is compared.
     */
    public fun verifyMessageIntegritySha256(
        key: ReadBuffer,
        factory: BufferFactory = BufferFactory.Default,
    ): Boolean {
        val src = source ?: return false
        val miAt = messageIntegritySha256Offset ?: return false
        val declaredLen = src.u16be(miAt + TYPE_FIELD_BYTES)
        if (declaredLen < MIN_SHA256_MI_BYTES || declaredLen > HMAC_SHA256_BYTES || declaredLen % ALIGNMENT != 0) {
            return false
        }
        val out = factory.allocate(HMAC_SHA256_BYTES.bytes, ByteOrder.BIG_ENDIAN)
        val mac = HmacSha256Mac(key)
        feedIntegrityPrefix(src, miAt, TLV_HEADER_BYTES + declaredLen, out) { mac.update(it) }
        mac.doFinalInto(out)
        out.resetForRead()
        // Compare only the declared (possibly truncated) prefix of the computed MAC. All three of these
        // are this call's own scratch — see [verifyMessageIntegrity] — so all three are given back.
        val computed = out.sliceOf(0, declaredLen)
        val onWire = src.sliceOf(miAt + TLV_HEADER_BYTES, miAt + TLV_HEADER_BYTES + declaredLen)
        return try {
            computed.constantTimeEquals(onWire)
        } finally {
            onWire.releaseIfOwnable()
            computed.releaseIfOwnable()
            out.releaseIfOwnable()
        }
    }

    // Feeds the integrity-covered prefix to [update]: the 20-byte header with its length field
    // rewritten to cover through the integrity attribute at [attrAt] (wire size [attrWireSize]), then
    // the cookie‖transaction-id‖preceding-attributes span — as three slices, no datagram mutation.
    private inline fun feedIntegrityPrefix(
        src: ReadBuffer,
        attrAt: Int,
        attrWireSize: Int,
        scratch: PlatformBuffer,
        update: (ReadBuffer) -> Unit,
    ) {
        val patchedLength = (attrAt - (sourceStart + StunHeader.SIZE_BYTES)) + attrWireSize
        // Each of these is absorbed by [update] before it returns. The views over the datagram are references to a pooled buffer's memory,
        // so each is released at once.
        val messageType = src.sliceOf(sourceStart, sourceStart + TYPE_FIELD_BYTES)
        update(messageType)
        messageType.releaseIfOwnable()
        // The rewritten length, in [scratch]: it holds nothing yet, and is empty again when this returns.
        scratch.writeUShort(patchedLength.toUShort())
        scratch.resetForRead()
        update(scratch)
        scratch.resetForWrite()
        val covered = src.sliceOf(sourceStart + TYPE_FIELD_BYTES + LENGTH_FIELD_BYTES, attrAt) // cookie‖txid‖attrs
        update(covered)
        covered.releaseIfOwnable()
    }

    /**
     * Serializes this message (header + attributes, each value padded to a 4-byte boundary) into a
     * freshly allocated read-ready buffer. The header length is derived from the attributes, so a
     * decoded message re-encodes byte-for-byte.
     */
    public fun encode(factory: BufferFactory = BufferFactory.Default): PlatformBuffer {
        val attrBytes = attributes.sumOf { TLV_HEADER_BYTES + paddedLength(it.length) }
        val dest = factory.allocate((StunHeader.SIZE_BYTES + attrBytes).bytes, ByteOrder.BIG_ENDIAN)
        writeInto(dest, header.copy(messageLength = attrBytes.toUShort()), attributes)
        dest.resetForRead()
        return dest
    }

    @InternalStunApi
    public companion object {
        /** FINGERPRINT XOR constant (RFC 8489 §14.7). */
        public const val FINGERPRINT_XOR: UInt = 0x5354554Eu

        internal const val TLV_HEADER_BYTES = 4 // attribute type(2) + length(2)
        private const val TYPE_FIELD_BYTES = 2
        private const val LENGTH_FIELD_BYTES = 2
        private const val ALIGNMENT = 4
        private const val UINT_BYTES = 4 // the FINGERPRINT value is a single u32 CRC (RFC 8489 §14.7)

        /** Smallest permitted MESSAGE-INTEGRITY-SHA256 value (RFC 8489 §14.6: 16..32, multiple of 4). */
        private const val MIN_SHA256_MI_BYTES = 16

        /** Padded on-wire length of a [len]-byte value (RFC 8489 §14: pad to a 4-byte boundary). */
        internal fun paddedLength(len: Int): Int = len + ((ALIGNMENT - (len % ALIGNMENT)) % ALIGNMENT)

        /**
         * Parses one STUN message from [source] (starting at its current position). Never throws on a
         * malformed datagram — every failure is a typed [Reject]. On success the attribute values are
         * zero-copy slices over [source].
         */
        public fun decode(source: ReadBuffer): StunDecodeResult {
            val start = source.position()
            if (source.limit() - start < StunHeader.SIZE_BYTES) return Reject(StunRejectReason.ShorterThanHeader)

            val header =
                try {
                    StunHeaderCodec.decode(source, DecodeContext.Empty)
                } catch (_: IllegalArgumentException) {
                    // The only guarded construction on the header path is StunMessageType's
                    // leading-bits invariant → not a STUN message.
                    return Reject(StunRejectReason.NotStunMethod)
                }
            if (header.magicCookie != Stun.MAGIC_COOKIE) {
                return Reject(StunRejectReason.BadMagicCookie(header.magicCookie))
            }
            val attrLen = header.messageLength.toInt()
            if (attrLen % ALIGNMENT != 0) return Reject(StunRejectReason.LengthNotAligned(attrLen))

            val attrStart = start + StunHeader.SIZE_BYTES
            val attrEnd = attrStart + attrLen
            if (attrEnd > source.limit()) {
                return Reject(StunRejectReason.Truncated(needed = attrEnd - start, available = source.limit() - start))
            }

            val attributes = mutableListOf<RawAttribute>()
            var miOffset: Int? = null
            var miSha256Offset: Int? = null
            var fpOffset: Int? = null
            var pos = attrStart

            // A reject part-way through the walk still owes the views built so far. Each attribute is
            // zero-copy — two references against the datagram on a pooled buffer (see [release]) — and a
            // Reject hands the caller no object to release them through, so abandoning them here pinned
            // the chunk permanently. That is peer-controlled input: a stream of malformed STUN would have
            // exhausted the pool without ever completing a parse.
            fun reject(reason: StunRejectReason): Reject {
                for (attribute in attributes) attribute.releaseViews()
                return Reject(reason)
            }
            while (pos < attrEnd) {
                if (pos + TLV_HEADER_BYTES > attrEnd) return reject(StunRejectReason.MalformedAttribute(pos))
                val type = StunAttributeType(source.u16be(pos).toUShort())
                val len = source.u16be(pos + TYPE_FIELD_BYTES)
                val valueStart = pos + TLV_HEADER_BYTES
                val paddedEnd = valueStart + paddedLength(len)
                if (paddedEnd > attrEnd) return reject(StunRejectReason.MalformedAttribute(pos))
                attributes += RawAttribute.ofWire(type, len, source.sliceOf(valueStart, paddedEnd))
                if (type == StunAttributeType.MessageIntegrity && miOffset == null) miOffset = pos
                if (type == StunAttributeType.MessageIntegritySha256 && miSha256Offset == null) miSha256Offset = pos
                if (type == StunAttributeType.Fingerprint && fpOffset == null) fpOffset = pos
                pos = paddedEnd
            }
            if (pos != attrEnd) return reject(StunRejectReason.MalformedAttribute(pos))

            return Success(StunMessage(header, attributes, source, start, miOffset, miSha256Offset, fpOffset))
        }

        /** Writes [header] then each attribute (type, length, value, zero-padding). */
        internal fun writeInto(
            dest: WriteBuffer,
            header: StunHeader,
            attributes: List<RawAttribute>,
        ) {
            StunHeaderCodec.encode(dest, header, EncodeContext.Empty)
            for (attr in attributes) {
                dest.writeUShort(attr.type.value)
                dest.writeUShort(attr.length.toUShort())
                // paddedValue already carries the 4-byte-boundary padding (real bytes for a decoded
                // attribute, zeros for a built one), so MESSAGE-INTEGRITY over it stays valid.
                val pv = attr.paddedValue
                val p = pv.position()
                dest.write(pv)
                pv.position(p)
            }
        }
    }
}

/** Big-endian absolute 16-bit read — byte-order-independent, for the TLV walk. */
internal fun ReadBuffer.u16be(index: Int): Int = ((get(index).toInt() and 0xFF) shl Byte.SIZE_BITS) or (get(index + 1).toInt() and 0xFF)

/** Big-endian absolute 32-bit read. */
internal fun ReadBuffer.u32be(index: Int): UInt = ((u16be(index).toLong() shl Short.SIZE_BITS) or u16be(index + 2).toLong()).toUInt()

/**
 * A zero-copy big-endian slice view of `[start, endExclusive)` that does **not** disturb this
 * buffer's position/limit. The slice shares storage (the slice-lifetime contract applies).
 */
internal fun ReadBuffer.sliceOf(
    start: Int,
    endExclusive: Int,
): ReadBuffer {
    val savedPos = position()
    val savedLimit = limit()
    position(0)
    setLimit(endExclusive)
    position(start)
    val view = slice(ByteOrder.BIG_ENDIAN)
    position(0)
    setLimit(savedLimit)
    position(savedPos)
    return view
}

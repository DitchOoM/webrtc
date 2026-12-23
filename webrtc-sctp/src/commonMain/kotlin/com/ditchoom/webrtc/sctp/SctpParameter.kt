package com.ditchoom.webrtc.sctp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeUInt
import kotlin.jvm.JvmInline

/**
 * An INIT / INIT-ACK parameter type (RFC 4960 §3.2.1) — a 16-bit registry point wrapped so it is
 * never a bare `UShort`. Like a chunk type, the two high bits carry the [unrecognizedAction] a
 * receiver applies when it does not recognize the parameter.
 */
@JvmInline
@InternalSctpApi
public value class ParameterType(
    public val value: UShort,
) {
    /** RFC 4960 §3.2.1 policy for an unrecognized parameter, from the two high bits. */
    public val unrecognizedAction: UnrecognizedAction
        get() = UnrecognizedAction.ofHighBits(value.toInt() ushr PARAM_HIGH_BITS_SHIFT)

    @InternalSctpApi
    public companion object {
        private const val PARAM_HIGH_BITS_SHIFT = 14

        public val HeartbeatInfo: ParameterType = ParameterType(1u)
        public val Ipv4Address: ParameterType = ParameterType(5u)
        public val Ipv6Address: ParameterType = ParameterType(6u)
        public val StateCookie: ParameterType = ParameterType(7u)
        public val UnrecognizedParameter: ParameterType = ParameterType(8u)
        public val CookiePreservative: ParameterType = ParameterType(9u)
        public val SupportedAddressTypes: ParameterType = ParameterType(12u)

        // ── RFC 6525 stream reconfiguration (§4) ──────────────────────────────────────────────────
        // All six sit in the `00` high-bit range: a receiver that does not recognize one stops
        // processing and discards, which is why an endpoint only ever sends these to a peer that
        // advertised RE-CONFIG in its Supported Extensions.

        /** Outgoing SSN Reset Request (RFC 6525 §4.1) — reset the SENDER's outgoing streams. */
        public val OutgoingSsnResetRequest: ParameterType = ParameterType(0x000Du)

        /** Incoming SSN Reset Request (RFC 6525 §4.2) — ask the peer to reset ITS outgoing streams. */
        public val IncomingSsnResetRequest: ParameterType = ParameterType(0x000Eu)

        /** SSN/TSN Reset Request (RFC 6525 §4.3) — reset every SSN and both TSN spaces. */
        public val SsnTsnResetRequest: ParameterType = ParameterType(0x000Fu)

        /** Re-configuration Response (RFC 6525 §4.4) — the result of a request, by sequence number. */
        public val ReConfigResponse: ParameterType = ParameterType(0x0010u)

        /** Add Outgoing Streams Request (RFC 6525 §4.5) — grow the sender's outgoing stream space. */
        public val AddOutgoingStreamsRequest: ParameterType = ParameterType(0x0011u)

        /** Add Incoming Streams Request (RFC 6525 §4.6) — grow the sender's incoming stream space. */
        public val AddIncomingStreamsRequest: ParameterType = ParameterType(0x0012u)

        /**
         * Zero Checksum Acceptable (RFC 9653 §4) — "I will accept packets from you whose checksum field
         * is zero, provided error detection method EDMID is in use".
         *
         * Its two high bits are `10`, so a receiver that has never heard of RFC 9653 is REQUIRED to skip
         * it and keep processing the rest of the chunk (RFC 9260 §3.2.1). That is what makes advertising
         * it safe against every peer this library already interoperates with.
         */
        public val ZeroChecksumAcceptable: ParameterType = ParameterType(0x8001u)

        /** Supported Extensions (RFC 5061 §4.2.7) — the chunk types this endpoint understands. */
        public val SupportedExtensions: ParameterType = ParameterType(0x8008u)

        /** Forward-TSN-Supported (RFC 3758 §3.1) — a zero-length flag advertising PR-SCTP. */
        public val ForwardTsnSupported: ParameterType = ParameterType(0xC000u)
    }
}

/**
 * One INIT/INIT-ACK parameter as a **type + zero-copy value view** (RFC 4960 §3.2.1). The TLV framing
 * (2-byte type, 2-byte length, value, pad to a 4-byte boundary) is owned by the chunk decoder.
 *
 * Like STUN's `RawAttribute`, the construction stores [paddedValue] — the value including its trailing
 * pad to the 4-byte boundary (bounded to the chunk's declared region, so a final unpadded parameter
 * keeps only its real bytes) — so decode→encode reproduces the chunk byte-for-byte. [value] is the
 * declared-length view the typed interpreters read; [length] excludes padding. On decode both are
 * slices over the datagram (never an array — ARCHITECTURE §6), so a parameter must not outlive that buffer's
 * scope; the companion builders produce caller-owned buffers with zero padding.
 */
@InternalSctpApi
public class SctpParameter internal constructor(
    public val type: ParameterType,
    public val length: Int,
    internal val paddedValue: ReadBuffer,
) {
    /** The declared-length value view (padding excluded) — what the typed interpreters read. */
    public val value: ReadBuffer = paddedValue.sliceOf(0, minOf(length, paddedValue.remaining()))

    /**
     * Give back both views this parameter holds. See `SctpPacket.release` for why decoding needs a
     * release at all: on a pooled datagram every one of these slices is a reference against the chunk,
     * and [value] is derived in the constructor so it exists whether or not anyone reads it.
     */
    internal fun releaseViews() {
        value.freeIfNeeded()
        paddedValue.freeIfNeeded()
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is SctpParameter && type == other.type && length == other.length && value.contentEquals(other.value))

    override fun hashCode(): Int = HASH_SEED * type.value.hashCode() + length

    override fun toString(): String = "SctpParameter(type=0x${type.value.toString(HEX)}, length=$length)"

    @InternalSctpApi
    public companion object {
        private const val HASH_SEED = 31
        private const val HEX = 16

        /**
         * A parameter whose whole value is one 32-bit word — the shape of every fixed-width parameter
         * this stack builds (Zero Checksum Acceptable's EDMID, HEARTBEAT's probe nonce).
         *
         * Exists so a value class does not have to become a buffer to reach the wire. Going through
         * [ofValue] cost **two** allocations and a copy to move four bytes: a scratch for the caller to
         * write into, then the padded buffer `ofValue` copies it to — and the caller then had to
         * remember to release the scratch, which two builders here did not. A `UInt` is already exactly
         * a padded 4-byte value, so it is written straight into the one buffer that survives.
         *
         * **[factory] defaults to the ambient allocator on purpose, and directive #6 is not yet satisfied
         * here.** Passing the association's injected (pooled) factory is what the parameter *should* get,
         * and it is accepted so the seam exists — but an outbound chunk currently has **no owner**:
         * `releaseViews()` runs only on the inbound decode path, and `SctpAssociation` retains `localInit`
         * and `cookieEcho` to re-encode on retransmission, so there is no point at which an outbound
         * parameter's buffer is provably dead. On the ambient factory that is invisible (release is a
         * no-op and the pool census cannot see it); on a pooled one it is a leak the ownership fixtures
         * catch immediately. Thread the injected factory through only together with an outbound-chunk
         * release path — see the follow-up issue.
         */
        public fun ofU32(
            type: ParameterType,
            value: UInt,
            factory: BufferFactory = BufferFactory.managed(),
        ): SctpParameter {
            val padded = factory.allocate(U32_BYTES.bytes, ByteOrder.BIG_ENDIAN)
            padded.writeUInt(value)
            padded.resetForRead()
            return SctpParameter(type, U32_BYTES, padded)
        }

        /** Wraps a caller-built, exactly-[declared]-remaining-byte value, zero-padding to a 4-byte boundary. */
        public fun ofValue(
            type: ParameterType,
            declared: ReadBuffer,
            factory: BufferFactory = BufferFactory.managed(),
        ): SctpParameter {
            val len = declared.remaining()
            val padded = factory.allocate(paddedLength(len).bytes, ByteOrder.BIG_ENDIAN)
            val dp = declared.position()
            padded.write(declared)
            declared.position(dp)
            repeat(paddedLength(len) - len) { padded.writeByte(0) }
            padded.resetForRead()
            return SctpParameter(type, len, padded)
        }

        /** Wraps a decoded on-wire span: [paddedView] is the padding-inclusive slice, [length] the declared value length. */
        internal fun ofWire(
            type: ParameterType,
            length: Int,
            paddedView: ReadBuffer,
        ): SctpParameter = SctpParameter(type, length, paddedView)

        /** Forward-TSN-Supported (RFC 3758 §3.1) — a zero-length parameter. */
        public fun forwardTsnSupported(): SctpParameter = SctpParameter(ParameterType.ForwardTsnSupported, 0, ReadBuffer.EMPTY_BUFFER)

        /**
         * Zero Checksum Acceptable (RFC 9653 §4) — a 4-byte value holding the [ErrorDetectionMethodId]
         * this endpoint is willing to rely on for packets it receives, so the wire Length field is 8.
         */
        public fun zeroChecksumAcceptable(
            method: ErrorDetectionMethodId,
            factory: BufferFactory = BufferFactory.managed(),
        ): SctpParameter = ofU32(ParameterType.ZeroChecksumAcceptable, method.value, factory)

        /** Supported Extensions (RFC 5061 §4.2.7) — one chunk-type byte per supported extension. */
        public fun supportedExtensions(
            types: List<SctpChunkType>,
            factory: BufferFactory = BufferFactory.managed(),
        ): SctpParameter {
            // Written straight into the padded buffer: the value is already its own wire form, so the
            // scratch-then-copy `ofValue` round trip bought nothing but an allocation nobody released.
            val padded = factory.allocate((maxOf(1, paddedLength(types.size))).bytes, ByteOrder.BIG_ENDIAN)
            for (t in types) padded.writeByte(t.value.toByte())
            repeat(paddedLength(types.size) - types.size) { padded.writeByte(0) }
            padded.resetForRead()
            return SctpParameter(ParameterType.SupportedExtensions, types.size, padded)
        }
    }
}

/**
 * The chunk types listed by a Supported Extensions parameter (RFC 5061 §4.2.7), or `null` if this is
 * not that parameter. Each byte is one [SctpChunkType]; a total read (never throws on hostile length).
 */
@InternalSctpApi
public fun SctpParameter.asSupportedExtensions(): List<SctpChunkType>? {
    if (type != ParameterType.SupportedExtensions) return null
    val v = value
    val n = minOf(length, v.remaining())
    val out = ArrayList<SctpChunkType>(n)
    for (i in 0 until n) out += SctpChunkType(v.get(i).toUByte())
    return out
}

/**
 * This parameter read as an RFC 9653 §4 Zero Checksum Acceptable parameter — the peer's declaration that
 * it will accept a zero checksum from us, and under which error detection method.
 *
 * A total read over peer-controlled bytes: a wrong Length or a value view too short to hold the 32-bit
 * EDMID is [ZeroChecksumParameterDecode.Malformed], never a throw and never a chunk-level reject. The
 * type's two high bits (`10`) say a receiver that cannot make sense of this parameter must skip it and
 * carry on, so an INIT that is otherwise perfectly good must still establish an association.
 *
 * An identifier this library has never heard of decodes cleanly as
 * [ZeroChecksumParameterDecode.Advertised]. It is data to compare and decline, not an error: the registry
 * is IANA's, and refusing to parse a conforming peer's advertisement would turn a missed optimization
 * into a failed handshake.
 */
@InternalSctpApi
public fun SctpParameter.asZeroChecksumAcceptable(): ZeroChecksumParameterDecode {
    if (type != ParameterType.ZeroChecksumAcceptable) return ZeroChecksumParameterDecode.NotZeroChecksum
    val v = value
    // RFC 9653 §4: "This field holds the length in bytes of the chunk parameter; the value MUST be 8."
    // `length` here is the VALUE length, so the wire Length it reports is TLV header + value.
    if (length != EDMID_BYTES || v.remaining() < EDMID_BYTES) {
        return ZeroChecksumParameterDecode.Malformed(TLV_HEADER_BYTES + length)
    }
    return ZeroChecksumParameterDecode.Advertised(ErrorDetectionMethodId(v.u32(0)))
}

/** A 32-bit parameter value — already 4-byte aligned, so [paddedLength] is the identity on it. */
internal const val U32_BYTES = 4

/** RFC 9653 §4: the EDMID is a 32-bit unsigned integer, so the parameter's value is always four bytes. */
private const val EDMID_BYTES = U32_BYTES

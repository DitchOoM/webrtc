package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.crc32
import com.ditchoom.buffer.crypto.HMAC_SHA1_BYTES
import com.ditchoom.buffer.crypto.HMAC_SHA256_BYTES
import com.ditchoom.buffer.crypto.HmacSha1Mac
import com.ditchoom.buffer.crypto.HmacSha256Mac
import com.ditchoom.buffer.writeText
import com.ditchoom.buffer.writeUInt
import com.ditchoom.buffer.writeULong
import com.ditchoom.buffer.writeUShort

/**
 * Writes an outgoing STUN message (RFC 8489) into one buffer of [factory], attribute by attribute, in the order they are added.
 * MESSAGE-INTEGRITY and FINGERPRINT come last, in that order: each is computed over what is written so far, with the length in the
 * header already covering the attribute itself (sections 14.5 to 14.7).
 *
 * The message is the only thing allocated, unless it outgrows the usual size. [encode] hands it over and ends the builder.
 */
@InternalStunApi
public class StunMessageBuilder(
    messageType: StunMessageType,
    transactionId: TransactionId,
    private val factory: BufferFactory = BufferFactory.Default,
) {
    private enum class Stage { Open, Fingerprinted, Handed }

    private var out: PlatformBuffer = factory.allocate(USUAL_BYTES.bytes, ByteOrder.BIG_ENDIAN)
    private var stage = Stage.Open

    init {
        StunHeaderCodec.encode(out, StunHeader(messageType, 0u, Stun.MAGIC_COOKIE, transactionId), EncodeContext.Empty)
    }

    /** Adds [attribute]. One made by the builders of [RawAttribute] is used up by this; one decoded from a message is not. */
    public fun add(attribute: RawAttribute): StunMessageBuilder {
        begin(attribute.type, attribute.length)
        // The padding of a decoded attribute is kept as it came: an integrity value covers it.
        val padded = attribute.paddedValue
        val at = padded.position()
        out.write(padded)
        padded.position(at)
        if (attribute.owned) attribute.releaseViews()
        return this
    }

    /** Adds an attribute of [type] whose value is [text] in UTF-8. */
    public fun addText(
        type: StunAttributeType,
        text: String,
    ): StunMessageBuilder {
        val length = Utf8.Lenient.size(text)
        begin(type, length)
        out.writeText(text, Utf8.Lenient)
        return pad(length)
    }

    /** Adds an attribute of [type] whose value is the 32 bits of [value]. */
    public fun addUInt(
        type: StunAttributeType,
        value: UInt,
    ): StunMessageBuilder {
        begin(type, UInt.SIZE_BYTES)
        out.writeUInt(value)
        return this
    }

    /** Adds an attribute of [type] whose value is the 64 bits of [value]. */
    public fun addULong(
        type: StunAttributeType,
        value: ULong,
    ): StunMessageBuilder {
        begin(type, ULong.SIZE_BYTES)
        out.writeULong(value)
        return this
    }

    /** Adds an attribute of [type] without a value: being there is what it says. */
    public fun addFlag(type: StunAttributeType): StunMessageBuilder {
        begin(type, 0)
        return this
    }

    /** Adds [address] in the obfuscated form of RFC 8489 section 14.2, as XOR-MAPPED-ADDRESS and its relatives have it. */
    public fun addXorAddress(
        type: StunAttributeType,
        address: TransportAddress,
        transactionId: TransactionId,
    ): StunMessageBuilder {
        begin(type, RawAttribute.addressBytes(address))
        RawAttribute.writeAddress(out, address, transactionId)
        return this
    }

    /** Adds MESSAGE-INTEGRITY (HMAC-SHA1 under [key]) over everything added so far. */
    public fun addMessageIntegrity(key: ReadBuffer): StunMessageBuilder {
        val mac = HmacSha1Mac(key)
        covered("MESSAGE-INTEGRITY", HMAC_SHA1_BYTES) { mac.update(it) }
        begin(StunAttributeType.MessageIntegrity, HMAC_SHA1_BYTES)
        mac.doFinalInto(out)
        return this
    }

    /**
     * Adds MESSAGE-INTEGRITY-SHA256 (RFC 8489 section 14.6) over everything added so far, after [addMessageIntegrity] when both are
     * there. A usage that has negotiated truncation passes a [tagLengthBytes] of its own: a multiple of 4 from 16 to 32.
     */
    public fun addMessageIntegritySha256(
        key: ReadBuffer,
        tagLengthBytes: Int = HMAC_SHA256_BYTES,
    ): StunMessageBuilder {
        require(tagLengthBytes in MIN_SHA256_MI_BYTES..HMAC_SHA256_BYTES && tagLengthBytes % ALIGNMENT == 0) {
            "MESSAGE-INTEGRITY-SHA256 tag must be a multiple of 4 in $MIN_SHA256_MI_BYTES..$HMAC_SHA256_BYTES, got $tagLengthBytes"
        }
        val mac = HmacSha256Mac(key)
        covered("MESSAGE-INTEGRITY-SHA256", tagLengthBytes) { mac.update(it) }
        begin(StunAttributeType.MessageIntegritySha256, tagLengthBytes, room = HMAC_SHA256_BYTES)
        val at = out.position()
        mac.doFinalInto(out)
        out.position(at + tagLengthBytes) // what is cut off is written over, or left behind the message's end
        return this
    }

    /** Adds FINGERPRINT (CRC-32 with a constant) over everything added so far. Nothing can follow it. */
    public fun addFingerprint(): StunMessageBuilder {
        var crc = 0u
        covered("FINGERPRINT", UInt.SIZE_BYTES) { crc = it.crc32() }
        addUInt(StunAttributeType.Fingerprint, crc xor StunMessage.FINGERPRINT_XOR)
        stage = Stage.Fingerprinted
        return this
    }

    /** The finished message, ready to be read. It is the caller's to free, and the builder cannot be used again. */
    public fun encode(): PlatformBuffer {
        check(stage != Stage.Handed) { "this message was handed over already" }
        stage = Stage.Handed
        writeLength(following = 0)
        out.resetForRead()
        return out
    }

    /** Writes the head of an attribute, with room for [room] bytes of value. */
    private fun begin(
        type: StunAttributeType,
        length: Int,
        room: Int = StunMessage.paddedLength(length),
    ) {
        check(stage != Stage.Handed) { "this message was handed over already" }
        require(stage == Stage.Open) { "FINGERPRINT must be the last attribute" }
        val needed = StunMessage.TLV_HEADER_BYTES + room
        if (out.remaining() < needed) grow(needed)
        out.writeUShort(type.value)
        out.writeUShort(length.toUShort())
    }

    private fun pad(length: Int): StunMessageBuilder {
        repeat(StunMessage.paddedLength(length) - length) { out.writeByte(0) }
        return this
    }

    private fun grow(needed: Int) {
        val small = out
        out = factory.allocate(maxOf(small.capacity * 2, small.position() + needed).bytes, ByteOrder.BIG_ENDIAN)
        small.resetForRead()
        out.write(small)
        small.freeNativeMemory()
    }

    /** Hands what is written so far to [read], with a header that says an attribute of [length] bytes follows. */
    private inline fun covered(
        what: String,
        length: Int,
        read: (ReadBuffer) -> Unit,
    ) {
        require(stage == Stage.Open) { "$what must be added before FINGERPRINT (FINGERPRINT must be the last attribute)" }
        writeLength(following = StunMessage.TLV_HEADER_BYTES + length)
        val end = out.position()
        val room = out.limit()
        out.position(0)
        out.setLimit(end)
        read(out)
        out.setLimit(room)
        out.position(end)
    }

    private fun writeLength(following: Int) {
        val length = out.position() - StunHeader.SIZE_BYTES + following
        out[LENGTH_AT] = (length shr Byte.SIZE_BITS).toByte()
        out[LENGTH_AT + 1] = length.toByte()
    }

    @InternalStunApi
    public companion object {
        /** A connectivity check with its credentials, integrity value and fingerprint, and the usual names, fits. */
        private const val USUAL_BYTES = 192
        private const val LENGTH_AT = 2 // behind the message type
        private const val ALIGNMENT = 4 // STUN attribute 4-byte boundary (RFC 8489 §14)
        private const val MIN_SHA256_MI_BYTES = 16 // smallest negotiable MI-SHA256 tag (RFC 8489 §14.6)

        /** Starts a builder for `(stunClass, method)` with the given transaction id. */
        public fun of(
            stunClass: StunClass,
            method: StunMethod,
            transactionId: TransactionId,
            factory: BufferFactory = BufferFactory.Default,
        ): StunMessageBuilder = StunMessageBuilder(StunMessageType.of(stunClass, method), transactionId, factory)
    }
}

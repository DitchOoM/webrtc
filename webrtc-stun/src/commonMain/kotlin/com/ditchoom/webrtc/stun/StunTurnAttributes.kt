package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.getUnsignedInt
import com.ditchoom.buffer.getUnsignedShort
import com.ditchoom.buffer.writeUByte
import com.ditchoom.buffer.writeUInt
import com.ditchoom.buffer.writeUShort

/**
 * Codec-only typed builders/interpreters for the fixed-shape TURN attributes (RFC 8656) and the core
 * STUN UNKNOWN-ATTRIBUTES (RFC 8489 §14.9). This module ships the wire codec for these; the TURN client
 * state machine lives in `webrtc-ice`. XOR-PEER-ADDRESS / XOR-RELAYED-ADDRESS share XOR-MAPPED-ADDRESS's wire form, so
 * [RawAttribute.asXorMappedAddress] / [RawAttribute.ofXorMappedAddress] already cover them.
 */

private const val REQUESTED_TRANSPORT_BYTES = 4 // protocol(1) + RFFU(3)
private const val REQUESTED_ADDRESS_FAMILY_BYTES = 4 // family(1) + RFFU(3)
private const val CHANNEL_NUMBER_BYTES = 4 // channel(2) + RFFU(2)
private const val U32_BYTES = 4
private const val U16_BYTES = 2

/** IANA protocol number for UDP, the only REQUESTED-TRANSPORT value TURN defines (RFC 8656 §18.6). */
@InternalStunApi
public const val TURN_TRANSPORT_UDP: UByte = 17u

/** REQUESTED-ADDRESS-FAMILY family octets (RFC 8656 §18.9): the relay address family an Allocate asks for. */
@InternalStunApi
public const val TURN_FAMILY_IPV4: UByte = 0x01u

@InternalStunApi
public const val TURN_FAMILY_IPV6: UByte = 0x02u

/**
 * REQUESTED-ADDRESS-FAMILY (RFC 8656 §18.9): a 1-byte address family then 3 reserved bytes. An Allocate
 * MUST carry this to obtain an **IPv6** relay — absent it, the server allocates an IPv4 relay (RFC 8656
 * §7.2's default), which against a v6-only TURN server has no usable address (it falls back to loopback,
 * yielding a relay candidate no peer can reach → ICE `AllPairsFailed`).
 */
@InternalStunApi
public fun RawAttribute.Companion.ofRequestedAddressFamily(
    family: UByte,
    factory: BufferFactory = BufferFactory.Default,
): RawAttribute {
    val v = factory.allocate(REQUESTED_ADDRESS_FAMILY_BYTES.bytes, ByteOrder.BIG_ENDIAN)
    v.writeUByte(family)
    v.writeByte(0)
    v.writeShort(0)
    v.resetForRead()
    return ofScratch(StunAttributeType.RequestedAddressFamily, v, factory)
}

/** REQUESTED-ADDRESS-FAMILY family octet, or null if the value is malformed. */
@InternalStunApi
public fun RawAttribute.asRequestedAddressFamily(): UByte? = if (length == REQUESTED_ADDRESS_FAMILY_BYTES) value.get(0).toUByte() else null

/** LIFETIME (RFC 8656 §18.4): a u32 duration in seconds (Allocate/Refresh). */
@InternalStunApi
public fun RawAttribute.Companion.ofLifetime(
    seconds: UInt,
    factory: BufferFactory = BufferFactory.Default,
): RawAttribute {
    val v = factory.allocate(U32_BYTES.bytes, ByteOrder.BIG_ENDIAN)
    v.writeUInt(seconds)
    v.resetForRead()
    return ofScratch(StunAttributeType.Lifetime, v, factory)
}

/** LIFETIME seconds, or null if the value is not a u32. */
@InternalStunApi
public fun RawAttribute.asLifetimeSeconds(): UInt? = if (length == U32_BYTES) value.getUnsignedInt(0) else null

/** REQUESTED-TRANSPORT (RFC 8656 §18.6): a 1-byte protocol number then 3 reserved bytes. */
@InternalStunApi
public fun RawAttribute.Companion.ofRequestedTransport(
    protocol: UByte = TURN_TRANSPORT_UDP,
    factory: BufferFactory = BufferFactory.Default,
): RawAttribute {
    val v = factory.allocate(REQUESTED_TRANSPORT_BYTES.bytes, ByteOrder.BIG_ENDIAN)
    v.writeUByte(protocol)
    v.writeByte(0)
    v.writeShort(0)
    v.resetForRead()
    return ofScratch(StunAttributeType.RequestedTransport, v, factory)
}

/** REQUESTED-TRANSPORT protocol number, or null if the value is malformed. */
@InternalStunApi
public fun RawAttribute.asRequestedTransport(): UByte? = if (length == REQUESTED_TRANSPORT_BYTES) value.get(0).toUByte() else null

/** CHANNEL-NUMBER (RFC 8656 §18.1): a u16 channel then 2 reserved bytes. */
@InternalStunApi
public fun RawAttribute.Companion.ofChannelNumber(
    channel: UShort,
    factory: BufferFactory = BufferFactory.Default,
): RawAttribute {
    val v = factory.allocate(CHANNEL_NUMBER_BYTES.bytes, ByteOrder.BIG_ENDIAN)
    v.writeUShort(channel)
    v.writeShort(0)
    v.resetForRead()
    return ofScratch(StunAttributeType.ChannelNumber, v, factory)
}

/** CHANNEL-NUMBER value, or null if the value is malformed. */
@InternalStunApi
public fun RawAttribute.asChannelNumber(): UShort? = if (length == CHANNEL_NUMBER_BYTES) value.getUnsignedShort(0) else null

/**
 * UNKNOWN-ATTRIBUTES (RFC 8489 §14.9): the list of attribute types a 420 error response reports as
 * not-understood — a packed sequence of u16 types.
 */
@InternalStunApi
public fun RawAttribute.Companion.ofUnknownAttributes(
    types: List<StunAttributeType>,
    factory: BufferFactory = BufferFactory.Default,
): RawAttribute {
    val v = factory.allocate((types.size * U16_BYTES).coerceAtLeast(1).bytes, ByteOrder.BIG_ENDIAN)
    for (t in types) v.writeUShort(t.value)
    v.resetForRead()
    v.setLimit(types.size * U16_BYTES)
    return ofScratch(StunAttributeType.UnknownAttributes, v, factory)
}

/** The u16 attribute types carried by UNKNOWN-ATTRIBUTES, or null if the length isn't a u16 multiple. */
@InternalStunApi
public fun RawAttribute.asUnknownAttributes(): List<StunAttributeType>? {
    if (type != StunAttributeType.UnknownAttributes || length % U16_BYTES != 0) return null
    val out = ArrayList<StunAttributeType>(length / U16_BYTES)
    var i = 0
    while (i < length) {
        out += StunAttributeType(value.getUnsignedShort(i))
        i += U16_BYTES
    }
    return out
}

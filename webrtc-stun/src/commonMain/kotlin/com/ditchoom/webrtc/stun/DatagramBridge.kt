@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalTime::class, InternalSansIoApi::class)

package com.ditchoom.webrtc.stun

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.SystemEntropy
import kotlin.random.Random
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

// The seam between this module's cores (which speak `TransportAddress`, `kotlin.time.Instant` and an injected `Random`)
// and socket's datagram machines (`PeerKey`, `Nanos`). The bits of a PeerKey are a documented contract, so this is two
// field copies each way and nothing to keep in agreement with an engine.

/** The key of this address on a link: IPv4 `a.b.c.d` as `0xAABBCCDD`, IPv6 as two network-order words. */
@InternalStunApi
public fun TransportAddress.toPeerKey(): PeerKey =
    when (val a = ip) {
        is IpAddress.V4 -> PeerKey.v4(port.toInt(), a.bits)
        is IpAddress.V6 -> PeerKey.v6(port.toInt(), a.hi.toLong(), a.lo.toLong())
    }

/** This key as an address. @throws IllegalArgumentException for a key with no address (a socket not yet bound). */
@InternalStunApi
public fun PeerKey.toTransportAddress(): TransportAddress =
    when (family) {
        PeerFamily.V4 -> TransportAddress(IpAddress.V4(ipv4), port.toUShort())
        PeerFamily.V6 -> TransportAddress(IpAddress.V6(ipv6Hi, ipv6Lo), port.toUShort())
        PeerFamily.Unknown -> throw IllegalArgumentException("a key with no address is not a transport address")
    }

private val EPOCH: Instant = Instant.fromEpochSeconds(0)

/** A machine's clock reading as the instant the cores are called with (the same origin every time). */
@InternalStunApi
public fun Nanos.toInstant(): Instant = EPOCH + raw.nanoseconds

/** The core's instant as a machine clock reading. */
@InternalStunApi
public fun Instant.toNanos(): Nanos = Nanos((this - EPOCH).inWholeNanoseconds)

/**
 * The production source of the cores' injected `Random`: socket's [SystemEntropy], the only generator production code draws
 * from. A test passes its own seeded `Random` where a constructor takes one; nothing in a main source set seeds.
 */
@InternalStunApi
public class EntropyRandom : Random() {
    private val entropy = SystemEntropy.shared

    override fun nextBits(bitCount: Int): Int = entropy.nextInt() ushr (Int.SIZE_BITS - bitCount)

    override fun nextInt(): Int = entropy.nextInt()

    override fun nextLong(): Long = entropy.nextLong()
}

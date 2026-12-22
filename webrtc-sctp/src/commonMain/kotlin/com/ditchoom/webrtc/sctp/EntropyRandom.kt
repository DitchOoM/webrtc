@file:OptIn(ExperimentalSansIoApi::class, InternalSansIoApi::class)

package com.ditchoom.webrtc.sctp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.SystemEntropy
import kotlin.random.Random

/** The operating system's random source as a [Random]: where every id and tag this module makes comes from. Tests seed a core instead. */
internal class EntropyRandom : Random() {
    private val entropy = SystemEntropy.shared

    override fun nextBits(bitCount: Int): Int = entropy.nextInt() ushr (Int.SIZE_BITS - bitCount)

    override fun nextInt(): Int = entropy.nextInt()

    override fun nextLong(): Long = entropy.nextLong()
}

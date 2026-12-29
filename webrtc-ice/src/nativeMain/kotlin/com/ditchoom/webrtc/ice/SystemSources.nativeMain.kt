@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.network.SystemSources
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.SOCK_DGRAM
import platform.posix.close
import platform.posix.connect
import platform.posix.getsockname
import platform.posix.socket
import kotlin.experimental.ExperimentalNativeApi

@OptIn(InternalSocketApi::class)
internal actual fun systemSources(): SystemSources = sourcesOf(sourceTo(Family.V4), sourceTo(Family.V6))

/** An address in a `sockaddr` begins at [at], and what comes before it is the family, the port and, for IPv6, the flow. */
private enum class Family(
    val number: Int,
    val size: Int,
    val at: Int,
) {
    V4(AF_INET, 16, 4),
    V6(AF_INET6, 28, 8),
}

/** Connecting a UDP socket sends nothing: the system chooses the way, and with it the address. */
private fun sourceTo(family: Family): IpAddress? {
    val probe = socket(family.number, SOCK_DGRAM, 0)
    if (probe < 0) return null
    try {
        return memScoped {
            val name = allocArray<UByteVar>(family.size)
            // Darwin has the length in front of a family of one byte; Linux has a family of two.
            val isDarwin = Platform.osFamily != OsFamily.LINUX
            name[0] = (if (isDarwin) family.size else family.number).toUByte()
            name[1] = (if (isDarwin) family.number else 0).toUByte()
            name[PORT_LOW] = FAR_PORT.toUByte()
            when (val far = far(family)) {
                is IpAddress.V4 -> name.write(family.at, far.bits.toLong() shl Int.SIZE_BITS, Int.SIZE_BYTES)
                is IpAddress.V6 -> {
                    name.write(family.at, far.hi, Long.SIZE_BYTES)
                    name.write(family.at + Long.SIZE_BYTES, far.lo, Long.SIZE_BYTES)
                }
            }
            if (connect(probe, name.reinterpret(), family.size.toUInt()) != 0) return null
            val size = alloc<UIntVar>()
            size.value = family.size.toUInt()
            if (getsockname(probe, name.reinterpret(), size.ptr) != 0) return null
            val first = name.read(family.at, if (family == Family.V4) Int.SIZE_BYTES else Long.SIZE_BYTES)
            val source =
                if (family ==
                    Family.V4
                ) {
                    IpAddress.V4(first.toInt())
                } else {
                    IpAddress.V6(first, name.read(family.at + Long.SIZE_BYTES, Long.SIZE_BYTES))
                }
            source.takeUnless { it == ANY_V4 || it == ANY_V6 }
        }
    } finally {
        close(probe)
    }
}

private fun far(family: Family): IpAddress =
    when (family) {
        Family.V4 -> IpAddress(FAR_V4)
        Family.V6 -> IpAddress(FAR_V6)
    }

/** The first [count] bytes of [value], the highest first. */
private fun CArrayPointer<UByteVar>.write(
    at: Int,
    value: Long,
    count: Int,
) {
    for (i in 0 until count) this[at + i] = (value ushr (Long.SIZE_BITS - Byte.SIZE_BITS * (i + 1))).toUByte()
}

private fun CArrayPointer<UByteVar>.read(
    at: Int,
    count: Int,
): Long {
    var value = 0L
    for (i in 0 until count) value = (value shl Byte.SIZE_BITS) or this[at + i].toLong()
    return value
}

private const val PORT_LOW = 3
private val ANY_V4 = IpAddress.V4(0)
private val ANY_V6 = IpAddress.V6(0, 0)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.crc32

/** What a STUN datagram is, as far as whoever hands it on has to know. */
internal enum class StunKind {
    /** Not STUN, or cut, or with a method that is not Binding. */
    Other,

    /** A request that names a user: a check. */
    Check,

    /** A request that names nobody and asks nothing but where it comes from. */
    Question,

    /** The answer to a request, good or bad. */
    Answer,

    /** To the peer, without an answer. */
    Indication,
}

/**
 * Reads of a STUN datagram (RFC 8489 section 5) whom it is for, in place and without making anything. It verifies nothing but the form: that is the
 * agent's, which has the keys. One thread uses it.
 */
internal class StunPeek {
    /** The part of the user name before its colon, which is the receiver's (RFC 8445 section 7.2.2), as the words [ufragWords] makes of it. */
    var userA = 0L
        private set
    var userB = 0L
        private set
    var userC = 0L
        private set

    /** The transaction id, 8 bytes and 4. */
    var idA = 0L
        private set
    var idB = 0L
        private set

    /** Whether a [StunKind.Question] had a fingerprint, so that its answer has one. */
    var fingerprint = Fingerprint.Absent
        private set

    enum class Fingerprint { Absent, Right, Wrong }

    fun read(
        d: ReadBuffer,
        at: Int,
        length: Int,
    ): StunKind {
        if (length < HEADER || (length and 3) != 0) return StunKind.Other
        if (d.u16(at + 2) != length - HEADER || d.u32(at + 4) != COOKIE) return StunKind.Other
        idA = (d.u32(at + 8) shl Int.SIZE_BITS) or d.u32(at + 12)
        idB = d.u32(at + 16)
        return when (d.u16(at)) {
            BINDING_REQUEST -> request(d, at, length)
            BINDING_SUCCESS, BINDING_ERROR -> StunKind.Answer
            BINDING_INDICATION -> StunKind.Indication
            else -> StunKind.Other
        }
    }

    private fun request(
        d: ReadBuffer,
        start: Int,
        length: Int,
    ): StunKind {
        fingerprint = Fingerprint.Absent
        val end = start + length
        var at = start + HEADER
        var kind = StunKind.Question
        while (at < end) {
            val type = d.u16(at)
            val size = d.u16(at + 2)
            val value = at + ATTRIBUTE_HEADER
            if (value + size > end) return StunKind.Other
            when {
                type == USERNAME -> return if (user(d, value, size)) StunKind.Check else StunKind.Other
                type == FINGERPRINT -> {
                    // It is the last one (section 14.7).
                    if (size != Int.SIZE_BYTES || value + size != end) return StunKind.Other
                    val right = (d.crc32(start, at - start) xor FINGERPRINT_XOR).toLong() == d.u32(value)
                    fingerprint = if (right) Fingerprint.Right else Fingerprint.Wrong
                }
                // What has to be understood and is not (section 6.3.1), such as the wish for an answer to or from another address.
                type < OPTIONAL -> kind = StunKind.Other
            }
            at = value + ((size + 3) and 3.inv())
        }
        return if (fingerprint == Fingerprint.Wrong) StunKind.Other else kind
    }

    private fun user(
        d: ReadBuffer,
        at: Int,
        size: Int,
    ): Boolean {
        userA = 0
        userB = 0
        for (i in 0 until size) {
            val c = d.u8(at + i)
            if (c == COLON) {
                userC = ufragKind(i)
                return i > 0
            }
            if (i >= LONGEST_UFRAG) return false
            if (i < Long.SIZE_BYTES) userA = (userA shl Byte.SIZE_BITS) or c.toLong() else userB = (userB shl Byte.SIZE_BITS) or c.toLong()
        }
        return false
    }

    companion object {
        const val HEADER = 20
        private const val ATTRIBUTE_HEADER = 4
        private const val COOKIE = 0x2112A442L
        private const val BINDING_REQUEST = 0x0001
        private const val BINDING_INDICATION = 0x0011
        private const val BINDING_SUCCESS = 0x0101
        private const val BINDING_ERROR = 0x0111
        private const val USERNAME = 0x0006
        private const val FINGERPRINT = 0x8028
        private const val XOR_MAPPED_ADDRESS = 0x0020
        private const val OPTIONAL = 0x8000
        private const val COLON = 0x3A
        private const val FINGERPRINT_XOR = 0x5354554Eu

        /** A name of ours is far shorter. One of 256 characters, which is allowed, is not ours. */
        const val LONGEST_UFRAG = 16

        /** An IPv6 address with everything around it. */
        const val LARGEST_ANSWER = HEADER + ATTRIBUTE_HEADER + 20 + ATTRIBUTE_HEADER + 4

        /**
         * Writes the answer to the [StunKind.Question] this has just read: where it came from, and a fingerprint if it had one. It is 12 bytes longer
         * than the question for IPv4 and 24 for IPv6, whatever else the question holds, so sending questions in another's name gains nobody anything.
         */
        fun answer(
            question: StunPeek,
            from: SocketAddress,
            into: PlatformBuffer,
        ) {
            val ip = from.ip
            val v4 = v4Of(ip)
            val address = if (v4 == NOT_V4) 20 else 8
            val body = ATTRIBUTE_HEADER + address + if (question.fingerprint == Fingerprint.Right) ATTRIBUTE_HEADER + 4 else 0
            into.resetForWrite()
            into.put16(BINDING_SUCCESS)
            into.put16(body)
            into.put32(COOKIE)
            into.put32(question.idA ushr Int.SIZE_BITS)
            into.put32(question.idA)
            into.put32(question.idB)
            into.put16(XOR_MAPPED_ADDRESS)
            into.put16(address)
            into.put16(if (v4 == NOT_V4) 2 else 1)
            into.put16(from.port.number xor (COOKIE ushr 16).toInt())
            if (v4 != NOT_V4) {
                into.put32(v4 xor COOKIE)
            } else {
                val v6 = ip as IpAddress.V6
                into.put32((v6.hi ushr Int.SIZE_BITS) xor COOKIE)
                into.put32(v6.hi xor (question.idA ushr Int.SIZE_BITS))
                into.put32((v6.lo ushr Int.SIZE_BITS) xor question.idA)
                into.put32(v6.lo xor question.idB)
            }
            if (question.fingerprint == Fingerprint.Right) {
                val covered = into.position()
                val crc = into.crc32(0, covered) xor FINGERPRINT_XOR
                into.put16(FINGERPRINT)
                into.put16(Int.SIZE_BYTES)
                into.put32(crc.toLong())
            }
            into.resetForRead()
        }

        private fun PlatformBuffer.put16(v: Int) {
            writeByte((v ushr 8).toByte())
            writeByte(v.toByte())
        }

        private fun PlatformBuffer.put32(v: Long) {
            put16((v ushr 16).toInt() and 0xFFFF)
            put16(v.toInt() and 0xFFFF)
        }

        /** The third word of a user's key: its kind, and how long its name is. */
        fun ufragKind(length: Int): Long = (KEY_UFRAG shl KIND_SHIFT) or length.toLong()

        /** Calls [use] with the three words [read] makes of the name [ufrag], which is one of ours. */
        inline fun <R> ufragWords(
            ufrag: String,
            use: (Long, Long, Long) -> R,
        ): R {
            require(ufrag.length in 1..LONGEST_UFRAG) { "a shared port knows its sessions by at most $LONGEST_UFRAG characters: $ufrag" }
            var a = 0L
            var b = 0L
            for (i in ufrag.indices) {
                val c = ufrag[i].code.toLong() and 0xFF
                if (i < Long.SIZE_BYTES) a = (a shl Byte.SIZE_BITS) or c else b = (b shl Byte.SIZE_BITS) or c
            }
            return use(a, b, ufragKind(ufrag.length))
        }
    }
}

internal const val KIND_SHIFT = 60
internal const val KEY_ADDRESS = 1L
internal const val KEY_UFRAG = 2L
internal const val KEY_TRANSACTION = 3L

internal fun ReadBuffer.u8(at: Int): Int = get(at).toInt() and 0xFF

internal fun ReadBuffer.u16(at: Int): Int = (u8(at) shl 8) or u8(at + 1)

internal fun ReadBuffer.u32(at: Int): Long = (u16(at).toLong() shl 16) or u16(at + 2).toLong()

internal const val NOT_V4 = -1L

/** The number of an IPv4 address, also of one written as IPv6 (`::ffff:a.b.c.d`), or [NOT_V4]. */
internal fun v4Of(ip: IpAddress): Long =
    when (ip) {
        is IpAddress.V4 -> ip.bits.toLong() and 0xFFFFFFFFL
        is IpAddress.V6 -> if (ip.hi == 0L && (ip.lo ushr Int.SIZE_BITS) == 0xFFFFL) ip.lo and 0xFFFFFFFFL else NOT_V4
    }

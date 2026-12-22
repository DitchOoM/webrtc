package com.ditchoom.webrtc.dtls.crypto

/**
 * The anti-replay window of one epoch's receive keys (RFC 6347 section 4.1.2.6, RFC 9147 section 4.5.1): the last 64
 * record numbers up to the highest one accepted. A record number inside it that was seen before, or below it, is a replay and
 * is dropped. It is consulted only after the record authenticated: an unauthenticated number must not move the window.
 */
internal class ReplayWindow {
    private var highest = -1L
    private var seen = 0uL

    /** True when [sequenceNumber] has not been accepted before and is not too old; it is then recorded. */
    fun accept(sequenceNumber: Long): Boolean {
        if (sequenceNumber > highest) {
            val shift = sequenceNumber - highest
            seen = if (shift >= WINDOW) 1uL else (seen shl shift.toInt()) or 1uL
            highest = sequenceNumber
            return true
        }
        val behind = highest - sequenceNumber
        if (behind >= WINDOW) return false
        val bit = 1uL shl behind.toInt()
        if (seen and bit != 0uL) return false
        seen = seen or bit
        return true
    }

    private companion object {
        const val WINDOW = 64L
    }
}

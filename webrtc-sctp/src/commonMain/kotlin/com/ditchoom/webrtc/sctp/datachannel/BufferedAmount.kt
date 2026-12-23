package com.ditchoom.webrtc.sctp.datachannel

import kotlin.jvm.JvmInline

/**
 * Bytes of application data queued on one data channel and not yet handed to the wire — W3C
 * `RTCDataChannel.bufferedAmount`.
 *
 * A value class rather than a `Long`, for the reason every identifier here is one: the two numbers a caller
 * holds at a `bufferedAmount` call site are a *depth* and a *threshold*, both counts of bytes, and the
 * compiler cannot tell them apart while they are `Long`s. It cannot tell them apart now either — they are
 * the same type — but a `Long` from somewhere else (a message size, a window) can no longer be passed by
 * accident, and that is the mistake worth foreclosing.
 *
 * Counts **application** bytes only (see [com.ditchoom.webrtc.sctp.association.SendOrigin]): the stack's own
 * RFC 8832 DCEP OPEN and ACK ride the same stream and are not something the application queued or can
 * drain.
 */
@JvmInline
public value class BufferedAmount(
    public val bytes: Long,
) : Comparable<BufferedAmount> {
    init {
        require(bytes >= 0L) { "a buffered amount cannot be negative, was $bytes" }
    }

    override fun compareTo(other: BufferedAmount): Int = bytes.compareTo(other.bytes)

    override fun toString(): String = "BufferedAmount($bytes bytes)"

    public companion object {
        /** Nothing queued — the threshold that means "wait until the channel has fully drained". */
        public val ZERO: BufferedAmount = BufferedAmount(0L)
    }
}

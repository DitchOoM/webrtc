package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeText
import com.ditchoom.webrtc.sctp.PayloadProtocolId

/**
 * A message as it goes on the wire. A text is encoded once, with [BufferFactory] of the stack or the session, so no caller has to allocate to
 * send a string; a binary one is the application's own buffer, is borrowed and never freed here.
 *
 * [wireByteCount] is what the RFC 8841 section 6 gate measures, taken from the message and not from its encoding: an empty one rides a marker byte
 * the peer's ceiling does not count, and it is the number a caller can pre-check with [DataChannelPayload.wireByteCount].
 */
internal class OutgoingMessage private constructor(
    val ppid: PayloadProtocolId,
    val payload: ReadBuffer,
    val wireByteCount: Long,
    private val owner: Owner,
) {
    private enum class Owner { Caller, Us }

    /** Call once, when nobody reads [payload] any more. */
    fun release() {
        if (owner == Owner.Us) payload.freeIfNeeded()
    }

    companion object {
        /** SCTP DATA must carry at least one byte, so an empty message rides a single 0x00 under a PPID that says so (RFC 8831 section 6.6). */
        fun of(
            message: DataChannelPayload,
            factory: BufferFactory,
        ): OutgoingMessage {
            // Read before the encoding, because it is also what sizes the encoding's buffer exactly.
            val count = message.wireByteCount
            return when (message) {
                is DataChannelPayload.Binary ->
                    if (count == 0L) {
                        OutgoingMessage(PayloadProtocolId.WebRtcBinaryEmpty, singleZeroByte(factory), count, Owner.Us)
                    } else {
                        OutgoingMessage(PayloadProtocolId.WebRtcBinary, message.bytes, count, Owner.Caller)
                    }
                is DataChannelPayload.Text ->
                    if (message.text.isEmpty()) {
                        OutgoingMessage(PayloadProtocolId.WebRtcStringEmpty, singleZeroByte(factory), count, Owner.Us)
                    } else {
                        OutgoingMessage(PayloadProtocolId.WebRtcString, encodeUtf8(message.text, count, factory), count, Owner.Us)
                    }
            }
        }

        /**
         * UTF-8 encode a text message with the stack's injected factory (directive #6 — no ambient allocator),
         * sized to [sizeBytes] — the caller's already-computed `DataChannelPayload.wireByteCount`.
         *
         * Taking the size rather than deriving one is what makes this exact. It sized itself
         * `text.length * maxBytesPerChar` — **four times** the char count — and then hid the excess behind
         * `setLimit` rather than returning it, so a 64 KiB text message took a 256 KiB chunk to send 64 KiB.
         * On a pooled factory that is the chunk size the pool actually hands out, held for the whole send.
         *
         * Safe because `wireByteCount` and [Utf8.Lenient] agree **exactly**, on every target, which
         * `Utf8ByteCountTest` asserts against the encoder itself. That is stronger than what this could claim
         * before buffer 6.30.0, when the best available was "never under-states": `writeText` threw on the
         * JVM for an unpaired surrogate where a `TextEncoder`-backed target substituted U+FFFD, so a text
         * message carrying one — reachable from any application `send(Text(…))` — failed the send on one
         * platform and succeeded on another. [Utf8.Lenient] substitutes everywhere, so all four targets now
         * put the same bytes on the wire, and the allocation is exact rather than merely sufficient.
         */
        private fun encodeUtf8(
            text: CharSequence,
            sizeBytes: Long,
            factory: BufferFactory,
        ): ReadBuffer {
            val scratch = factory.allocate(sizeBytes.toInt().bytes, ByteOrder.BIG_ENDIAN)
            scratch.writeText(text, Utf8.Lenient)
            // `resetForRead` is flip — limit becomes the position the write left — so the exact agreement
            // above is what makes the buffer's window the encoded text and nothing else. No trailing
            // `setLimit` is needed to trim an over-allocation, because there no longer is one.
            scratch.resetForRead()
            return scratch
        }

        private fun singleZeroByte(factory: BufferFactory): ReadBuffer {
            val buf = factory.allocate(1.bytes, ByteOrder.BIG_ENDIAN)
            buf.writeByte(0)
            buf.resetForRead()
            buf.setLimit(1)
            return buf
        }
    }
}

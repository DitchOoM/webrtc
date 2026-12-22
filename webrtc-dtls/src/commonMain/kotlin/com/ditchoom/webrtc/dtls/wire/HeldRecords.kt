package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded

/**
 * Copies of records that came before the keys that open them (RFC 9147 section 4.2.1 allows to keep them), so that a flight
 * whose first message is late does not have to be sent again as a whole. Nobody has authenticated these bytes, so they
 * have a limit of their own beside the one of [ClearTextMessages]. Once
 * [maxBytes] are held, further records are dropped and never replace a held one, so a late flood costs the peer nothing, and
 * an early one costs it only the repetition it needed anyway.
 */
internal class HeldRecords(
    private val factory: BufferFactory,
    private val maxBytes: Int = 32 * 1024,
) {
    private val records = ArrayDeque<PlatformBuffer>()
    private var bytes = 0

    /** Keep a copy of `[start, end)` of [datagram]. */
    fun hold(
        datagram: ReadBuffer,
        start: Int,
        end: Int,
    ) {
        val size = end - start
        if (size <= 0 || bytes + size > maxBytes) return
        val copy = factory.allocate(size.bytes, ByteOrder.BIG_ENDIAN)
        val view = datagram.sliceOf(start, end)
        try {
            copy.write(view)
        } finally {
            view.freeIfNeeded()
        }
        copy.resetForRead()
        records += copy
        bytes += size
    }

    /** Hand every held record to [open], oldest first. What it can use is freed, the rest stays. */
    fun retry(open: (ReadBuffer) -> Boolean) {
        var untried = records.size
        while (untried-- > 0 && records.isNotEmpty()) { // [open] may end the handshake, which empties this
            val record = records.removeFirst()
            var used = true
            try {
                used = open(record)
            } finally {
                if (used) {
                    bytes -= record.remaining()
                    record.freeIfNeeded()
                } else {
                    records += record
                }
            }
        }
    }

    fun close() = retry { true }
}

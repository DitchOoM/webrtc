package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded

/**
 * Copies of records that came before the keys that open them (RFC 9147 section 4.2.1 allows to keep them), so that a flight
 * whose first message is late does not have to be sent again as a whole. Nobody has authenticated these bytes. They
 * have their own limit beside the one of [ReassemblyLimits]: together an unproven peer can make us hold at most 96 KiB. Once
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

    /** Hand every held record to [open], oldest first, and free it. */
    fun release(open: (ReadBuffer) -> Unit) {
        while (records.isNotEmpty()) {
            val record = records.removeFirst()
            bytes -= record.remaining()
            try {
                open(record)
            } finally {
                record.freeIfNeeded()
            }
        }
    }

    fun close() = release {}
}

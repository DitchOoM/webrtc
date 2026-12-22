package com.ditchoom.webrtc.dtls.crypto

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.crypto.VerificationFailed
import com.ditchoom.buffer.freeIfNeeded

/**
 * Where a record is decrypted into. It owns the buffer the AEAD writes to until the record has been opened. Releasing a buffer twice
 * releases it once, so it does not matter whether the AEAD has given it back already.
 */
internal class OpenedInto(
    private val factory: BufferFactory,
) : BufferFactory by factory {
    private sealed interface Taken {
        data object Nothing : Taken

        class One(
            val buffer: PlatformBuffer,
        ) : Taken
    }

    private var taken: Taken = Taken.Nothing

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = factory.allocate(size, byteOrder).also { taken = Taken.One(it) }

    /** What [open] gives, or null for a record that is not authentic. */
    inline fun orNothing(open: (BufferFactory) -> PlatformBuffer): PlatformBuffer? =
        try {
            open(this).also { forget() }
        } catch (_: VerificationFailed) {
            giveBack()
            null
        }

    fun forget() {
        taken = Taken.Nothing
    }

    fun giveBack() {
        (taken as? Taken.One)?.buffer?.freeIfNeeded()
        forget()
    }
}

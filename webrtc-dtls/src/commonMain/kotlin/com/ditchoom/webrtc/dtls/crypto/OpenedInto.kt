package com.ditchoom.webrtc.dtls.crypto

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.crypto.VerificationFailed
import com.ditchoom.buffer.freeIfNeeded

/**
 * Where a record is decrypted into. The AEAD takes its output from a factory, and when the tag does not match it throws without giving
 * that buffer back, which nobody else has seen: a peer could cost one buffer per forged record. This one remembers it.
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

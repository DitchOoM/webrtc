package com.ditchoom.webrtc.dtls.crypto

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.Aad
import com.ditchoom.buffer.crypto.Aead
import com.ditchoom.buffer.crypto.AesGcmKey
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.aesGcm
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.LeakTrackingFactory
import com.ditchoom.webrtc.dtls.engineCryptoAvailable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The buffer a record is decrypted into comes back once, whoever gives it back. */
class OpenedIntoTest {
    private fun buffer(size: Int): PlatformBuffer {
        val b = BufferFactory.deterministic().allocate(size.bytes, ByteOrder.BIG_ENDIAN)
        repeat(size) { b.writeByte(it.toByte()) }
        b.resetForRead()
        return b
    }

    /** Opens a record that is not authentic into [factory], as the AEAD does. */
    private fun fail(factory: BufferFactory): PlatformBuffer {
        val aead = (CryptoCapabilities.aesGcm as Aead.Blocking).ops
        val nonce = buffer(12)
        val sealed = buffer(48)
        val aad = buffer(5)
        val secret = buffer(16)
        val key = AesGcmKey.of(secret)
        try {
            return aead.openWithNonceBlocking(nonce, sealed, key, Aad.Of(aad), factory)
        } finally {
            key.close()
            for (b in listOf(nonce, sealed, aad, secret)) b.freeIfNeeded()
        }
    }

    @Test
    fun aRecordThatIsNotAuthenticGivesItsBufferBack() {
        if (!engineCryptoAvailable()) return
        val memory = LeakTrackingFactory()
        assertNull(OpenedInto(memory).orNothing { fail(it) })
        memory.assertPoolDrained("a record that is not authentic")
    }

    /** Then the two that are handed out next are two and not one. */
    @Test
    fun aBufferThatWasGivenBackAlreadyIsNotGivenBackAgain() {
        if (!engineCryptoAvailable()) return
        val memory = LeakTrackingFactory()
        val into = OpenedInto(memory)
        assertNull(
            into.orNothing { factory ->
                factory.allocate(32.bytes, ByteOrder.BIG_ENDIAN).freeIfNeeded()
                fail(BufferFactory.deterministic())
            },
        )
        val one = memory.allocate(32.bytes, ByteOrder.BIG_ENDIAN)
        val other = memory.allocate(32.bytes, ByteOrder.BIG_ENDIAN)
        one.writeByte(1)
        other.writeByte(2)
        one.resetForRead()
        assertEquals(1, one.readByte())
        one.freeIfNeeded()
        other.freeIfNeeded()
        memory.assertPoolDrained("a record that is not authentic")
    }

    @Test
    fun aRecordThatIsAuthenticIsItsReaders() {
        val memory = LeakTrackingFactory()
        val into = OpenedInto(memory)
        val opened = assertNotNull(into.orNothing { it.allocate(8.bytes, ByteOrder.BIG_ENDIAN) })
        into.giveBack()
        opened.writeByte(7) // still usable
        opened.freeIfNeeded()
        memory.assertPoolDrained("a record that is authentic")
    }
}

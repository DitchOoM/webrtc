package com.ditchoom.webrtc.dtls.crypto

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.Aad
import com.ditchoom.buffer.crypto.Aead
import com.ditchoom.buffer.crypto.AesGcmKey
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.SyncCapableAesGcmKey
import com.ditchoom.buffer.crypto.VerificationFailed
import com.ditchoom.buffer.crypto.aesGcm
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.secure

/**
 * DTLS 1.2 AEAD record protection for `AES_128_GCM` (RFC 5246 §6.2.3.3, RFC 5288, RFC 6347 §4.1.2). The
 * spike proved buffer-crypto's explicit-nonce AEAD maps 1:1 onto TLS GCM:
 *
 * - **nonce (12 B)** = `write_IV (4)` ‖ `explicit_nonce (8)`, where the explicit nonce is the record's
 *   64-bit `epoch (2) ‖ sequence_number (6)`. The 8-byte explicit part is also prepended to the wire
 *   fragment so the receiver reconstructs the nonce.
 * - **AAD (13 B)** = `epoch (2) ‖ sequence_number (6) ‖ type (1) ‖ version (2) ‖ plaintext_length (2)` —
 *   TLS 1.2's `seq_num ‖ TLSCompressed.type/version/length` with the 8-byte DTLS seq substituted.
 * - **wire fragment** = `explicit_nonce (8) ‖ ciphertext ‖ tag (16)`; buffer-crypto returns the bare
 *   `ciphertext ‖ tag`, so we frame the explicit nonce ourselves.
 *
 * One instance protects one connection: it holds the local write key/IV ([sealKey]/[sealIv]) and the
 * peer's ([openKey]/[openIv]), sliced from the key block by role. [close] frees the AEAD keys.
 */
internal class Dtls12RecordProtection private constructor(
    private val sealKey: SyncCapableAesGcmKey,
    private val sealIv: ReadBuffer,
    private val openKey: SyncCapableAesGcmKey,
    private val openIv: ReadBuffer,
    private val factory: BufferFactory,
) : AutoCloseable {
    private val ops =
        (CryptoCapabilities.aesGcm as? Aead.Blocking<AesGcmKey, SyncCapableAesGcmKey>)?.ops
            ?: error("AES-GCM blocking AEAD unavailable on this target (browsers delegate; the engine never runs here)")

    /** Encrypts [plaintext] into a wire fragment (`explicit_nonce ‖ ciphertext ‖ tag`). */
    fun seal(
        plaintext: ReadBuffer,
        epoch: Int,
        sequenceNumber: Long,
        contentType: Int,
        version: Int,
    ): ReadBuffer {
        val explicit = explicitNonce(epoch, sequenceNumber)
        val nonce = concat(sealIv, explicit)
        val aad = additionalData(epoch, sequenceNumber, contentType, version, plaintext.remaining())
        val ctTag = ops.sealWithNonceBlocking(sealKey, nonce, plaintext, Aad.Of(aad), factory)
        val fragment = factory.allocate((EXPLICIT_NONCE_BYTES + ctTag.remaining()).bytes, ByteOrder.BIG_ENDIAN)
        writeView(fragment, explicit)
        ctTag.position(0)
        fragment.write(ctTag)
        fragment.resetForRead()
        // Everything above is scratch for this one record and is copied into `fragment`: four buffers per
        // record sealed, which on a busy connection is four chunks per datagram sent.
        explicit.freeIfNeeded()
        nonce.freeIfNeeded()
        aad.freeIfNeeded()
        ctTag.freeIfNeeded()
        return fragment
    }

    private val replay = ReplayWindow()

    /**
     * Decrypts a wire [fragment]; returns the plaintext, or null if the fragment is too short or the tag
     * fails to verify — a decrypt failure is a dropped record in DTLS (RFC 6347), never a fatal fault at
     * this layer.
     */
    fun open(
        fragment: ReadBuffer,
        epoch: Int,
        sequenceNumber: Long,
        contentType: Int,
        version: Int,
    ): ReadBuffer? {
        val total = fragment.remaining()
        if (total < EXPLICIT_NONCE_BYTES + TAG_BYTES) return null
        val base = fragment.position()
        val explicit = sliceOf(fragment, base, base + EXPLICIT_NONCE_BYTES)
        val ctTag = sliceOf(fragment, base + EXPLICIT_NONCE_BYTES, base + total)
        val nonce = concat(openIv, explicit)
        val plaintextLen = ctTag.remaining() - TAG_BYTES
        val aad = additionalData(epoch, sequenceNumber, contentType, version, plaintextLen)
        return try {
            val plaintext =
                try {
                    ops.openWithNonceBlocking(nonce, ctTag, openKey, Aad.Of(aad), factory)
                } catch (_: VerificationFailed) {
                    return null
                }
            // Only an authenticated record may move the window (RFC 6347 section 4.1.2.6); a replay is dropped like a bad tag.
            if (replay.accept(sequenceNumber)) {
                plaintext
            } else {
                plaintext.freeIfNeeded()
                null
            }
        } finally {
            // **The failure path too**: a peer that can make one tag fail can otherwise cost a chunk per
            // datagram, remote-triggered. `explicit`/`ctTag` are borrows over the caller's fragment and
            // `nonce`/`aad` are ours; all four are spent the moment the AEAD returns either way.
            explicit.freeIfNeeded()
            ctTag.freeIfNeeded()
            nonce.freeIfNeeded()
            aad.freeIfNeeded()
        }
    }

    override fun close() {
        sealKey.close()
        openKey.close()
        // The two fixed IVs are this instance's own copies of the key block's ([fromKeyBlock]), retained
        // for its whole life, so nothing else can free them.
        sealIv.freeIfNeeded()
        openIv.freeIfNeeded()
    }

    private fun explicitNonce(
        epoch: Int,
        sequenceNumber: Long,
    ): ReadBuffer {
        val b = factory.allocate(EXPLICIT_NONCE_BYTES.bytes, ByteOrder.BIG_ENDIAN)
        b.writeByte(((epoch ushr 8) and 0xFF).toByte())
        b.writeByte((epoch and 0xFF).toByte())
        writeU48(b, sequenceNumber)
        b.resetForRead()
        return b
    }

    private fun additionalData(
        epoch: Int,
        sequenceNumber: Long,
        contentType: Int,
        version: Int,
        plaintextLen: Int,
    ): ReadBuffer {
        val b = factory.allocate(AAD_BYTES.bytes, ByteOrder.BIG_ENDIAN)
        b.writeByte(((epoch ushr 8) and 0xFF).toByte())
        b.writeByte((epoch and 0xFF).toByte())
        writeU48(b, sequenceNumber)
        b.writeByte((contentType and 0xFF).toByte())
        b.writeByte(((version ushr 8) and 0xFF).toByte())
        b.writeByte((version and 0xFF).toByte())
        b.writeByte(((plaintextLen ushr 8) and 0xFF).toByte())
        b.writeByte((plaintextLen and 0xFF).toByte())
        b.resetForRead()
        return b
    }

    private fun writeU48(
        dest: WriteBuffer,
        value: Long,
    ) {
        dest.writeByte(((value ushr 40) and 0xFF).toByte())
        dest.writeByte(((value ushr 32) and 0xFF).toByte())
        dest.writeByte(((value ushr 24) and 0xFF).toByte())
        dest.writeByte(((value ushr 16) and 0xFF).toByte())
        dest.writeByte(((value ushr 8) and 0xFF).toByte())
        dest.writeByte((value and 0xFF).toByte())
    }

    private fun concat(
        a: ReadBuffer,
        b: ReadBuffer,
    ): ReadBuffer {
        val out = factory.allocate((a.remaining() + b.remaining()).bytes, ByteOrder.BIG_ENDIAN)
        writeView(out, a)
        writeView(out, b)
        out.resetForRead()
        return out
    }

    private fun writeView(
        dest: WriteBuffer,
        view: ReadBuffer,
    ) {
        val p = view.position()
        dest.write(view)
        view.position(p)
    }

    private fun sliceOf(
        buf: ReadBuffer,
        start: Int,
        endExclusive: Int,
    ): ReadBuffer {
        val savedPos = buf.position()
        val savedLimit = buf.limit()
        buf.position(0)
        buf.setLimit(endExclusive)
        buf.position(start)
        val view = buf.slice(ByteOrder.BIG_ENDIAN)
        buf.position(0)
        buf.setLimit(savedLimit)
        buf.position(savedPos)
        return view
    }

    companion object {
        const val KEY_BYTES = 16
        const val FIXED_IV_BYTES = 4
        const val EXPLICIT_NONCE_BYTES = 8
        const val TAG_BYTES = 16
        private const val AAD_BYTES = 13

        /** AES-128-GCM key-block layout: `client_write_key(16) ‖ server_write_key(16) ‖ client_IV(4) ‖ server_IV(4)`. */
        const val KEY_BLOCK_BYTES = 2 * KEY_BYTES + 2 * FIXED_IV_BYTES

        /**
         * Splits the [keyBlock] by role into a directional record-protection instance. The client seals
         * with the `client_write_*` material and opens with the `server_write_*`; the server is the mirror.
         *
         * **Everything is copied, and the copy is load-bearing.** `AesGcmKey.of` already copies into a
         * wiped key, but the two fixed IVs are retained for the instance's whole life — so taking them as
         * *views* would make the key block un-releasable, and releasing it anyway is a use-after-free
         * rather than a leak: on a bare `deterministic()` factory a slice's own `freeNativeMemory()` is a
         * documented no-op and every read `checkOpen()`s the parent, so the first record sealed after the
         * key block was freed threw. (On a pooled factory the refcount hides it, which is exactly the kind
         * of difference that makes a bug show up only on one target.) With a copy, the caller may release
         * the key block the moment this returns — which is what it does.
         */
        fun fromKeyBlock(
            keyBlock: ReadBuffer,
            client: Boolean,
            factory: BufferFactory,
        ): Dtls12RecordProtection {
            val base = keyBlock.position()
            val secrets = factory.secure() // wiped when freed, like everything the key schedule hands out

            fun copy(
                off: Int,
                len: Int,
            ): ReadBuffer {
                val out = secrets.allocate(len.bytes, ByteOrder.BIG_ENDIAN)
                for (i in 0 until len) out.writeByte(keyBlock.get(base + off + i))
                out.resetForRead()
                return out
            }

            val clientKeyBytes = copy(0, KEY_BYTES)
            val clientKey = AesGcmKey.of(clientKeyBytes)
            clientKeyBytes.freeIfNeeded()
            val serverKeyBytes = copy(KEY_BYTES, KEY_BYTES)
            val serverKey = AesGcmKey.of(serverKeyBytes)
            serverKeyBytes.freeIfNeeded()
            val clientIv = copy(2 * KEY_BYTES, FIXED_IV_BYTES)
            val serverIv = copy(2 * KEY_BYTES + FIXED_IV_BYTES, FIXED_IV_BYTES)
            return if (client) {
                Dtls12RecordProtection(clientKey, clientIv, serverKey, serverIv, factory)
            } else {
                Dtls12RecordProtection(serverKey, serverIv, clientKey, clientIv, factory)
            }
        }
    }
}

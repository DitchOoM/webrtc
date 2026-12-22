package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.Sha256Digest
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.writeView

/**
 * The running handshake transcript for the TLS 1.2 Finished / CertificateVerify / extended-master-secret
 * hashes. Every handshake message contributes in its **normalized 12-byte-DTLS-header** form
 * (`fragment_offset = 0`, `fragment_length = length`) — the spike gotcha; [HandshakeMessage.transcriptInto]
 * emits exactly that. ChangeCipherSpec is a separate content type and is **not** part of the transcript.
 *
 * The bytes are retained (not folded into a streaming digest) because the schedule needs the hash at
 * several points — `session_hash` at ClientKeyExchange time, then again for each Finished — and
 * [Sha256Digest] is one-shot. The transcript is small (a few KB), so re-hashing on demand is cheap, and so is
 * the copy each [Candidate] has of it.
 */
internal class TranscriptHash(
    private val factory: BufferFactory,
    // DTLS 1.3 hashes each message in the TLS 1.3 4-byte-header form (msg_type ‖ length ‖ body), omitting
    // the DTLS message_seq/fragment fields (RFC 9147 §5.2); DTLS 1.2 hashes the full normalized 12-byte
    // header. The FSM picks the mode; everything else (session_hash, Finished, CertVerify input) is common.
    private val dtls13: Boolean = false,
) {
    private val messages = mutableListOf<ReadBuffer>()

    /** Appends [message] in its normalized transcript form (12-byte DTLS 1.2 or 4-byte DTLS 1.3 header). */
    fun append(message: HandshakeMessage) {
        val size = if (dtls13) message.transcript13Size else HandshakeMessage.HEADER_BYTES + message.length
        val buf = factory.allocate(size.bytes, ByteOrder.BIG_ENDIAN)
        if (dtls13) message.transcript13Into(buf) else message.transcriptInto(buf)
        buf.resetForRead()
        messages += buf
    }

    /** A transcript of its own that says the same so far. */
    fun fork(): TranscriptHash {
        val copy = TranscriptHash(factory, dtls13)
        for (m in messages) {
            val buf = factory.allocate(m.remaining().bytes, ByteOrder.BIG_ENDIAN)
            buf.writeView(m)
            buf.resetForRead()
            copy.messages += buf
        }
        return copy
    }

    /**
     * Drop the retained transcript. The whole point of this class is that it *keeps* every message —
     * a few KB per handshake — so nothing else can free them, and the FSM's own close is the only place
     * they stop being needed.
     */
    fun close() {
        releaseAll()
        messages.clear()
    }

    private fun releaseAll() {
        for (m in messages) m.freeIfNeeded()
    }

    /**
     * Collapses the current transcript (exactly the first ClientHello, in DTLS 1.3) into the synthetic
     * `message_hash` message the HelloRetryRequest transcript is computed over (RFC 8446 §4.4.1):
     *
     * ```
     * Transcript-Hash(CH1, HRR, ...) = Hash( message_hash        // 0xFE
     *                                        00 00 Hash.length    // uint24 = 32 for SHA-256
     *                                        Hash(CH1)            // the collapsed ClientHello1
     *                                        HRR ... )
     * ```
     *
     * After this call the transcript holds one synthetic message (`FE 00 00 20 ‖ SHA-256(CH1)`); the FSM
     * then appends the HelloRetryRequest and the second ClientHello normally. Both peers perform the same
     * collapse, so their running hashes stay byte-identical through the retried handshake.
     */
    fun collapseToMessageHash() {
        val hash = currentSha256()
        releaseAll()
        messages.clear()
        val synthetic = factory.allocate((HandshakeMessage.TLS13_HEADER_BYTES + 32).bytes, ByteOrder.BIG_ENDIAN)
        synthetic.writeByte(MESSAGE_HASH_TYPE.toByte()) // synthetic handshake type 254
        synthetic.writeByte(0) // uint24 length, high byte
        synthetic.writeByte(0)
        synthetic.writeByte(32) // SHA-256 output length
        val p = hash.position()
        synthetic.write(hash)
        hash.position(p)
        synthetic.resetForRead()
        hash.freeIfNeeded() // copied into `synthetic` above; nothing else holds it
        messages += synthetic
    }

    /**
     * The raw concatenation of every appended message, in order — the `handshake_messages` a TLS 1.2
     * CertificateVerify signs over (RFC 5246 §7.4.8; the signature scheme applies its own hash). Freshly
     * allocated, read-ready.
     */
    fun currentBytes(): ReadBuffer {
        val total = messages.sumOf { it.remaining() }
        val out = factory.allocate(maxOf(total, 1).bytes, ByteOrder.BIG_ENDIAN)
        for (m in messages) {
            val p = m.position()
            out.write(m)
            m.position(p)
        }
        out.resetForRead()
        return out
    }

    /** SHA-256 over every appended message, in order — the current transcript hash (32 bytes, read-ready). */
    fun currentSha256(): ReadBuffer {
        val digest = Sha256Digest()
        for (m in messages) {
            val p = m.position()
            digest.update(m)
            m.position(p)
        }
        val out = factory.allocate(32.bytes, ByteOrder.BIG_ENDIAN)
        digest.digestInto(out)
        digest.close()
        out.resetForRead()
        return out
    }

    private companion object {
        // The synthetic "message_hash" handshake type used only in the HelloRetryRequest transcript
        // (RFC 8446 §4.4.1). It never appears on the wire — it exists solely to collapse ClientHello1.
        const val MESSAGE_HASH_TYPE = 254
    }
}

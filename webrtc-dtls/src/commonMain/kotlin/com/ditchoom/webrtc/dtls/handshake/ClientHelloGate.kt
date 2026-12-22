package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.FragmentOrigin
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeReassembler
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.releaseDecodedViews

/** What a server knows about its peer before it picks a version. */
internal sealed interface GateResult {
    /** No complete, well-formed ClientHello yet. */
    data object Waiting : GateResult

    /** The first one, as a single unfragmented record. [record] is the receiver's to free. */
    sealed interface Opened : GateResult {
        val record: ReadBuffer
    }

    class OffersDtls13(
        override val record: ReadBuffer,
    ) : Opened

    class OffersDtls12Only(
        override val record: ReadBuffer,
    ) : Opened
}

/**
 * Stands before a server until a whole ClientHello has arrived. Everything else is dropped without effect, so not even one fragment of a large hello (a post-quantum key share needs two datagrams) decides the version.
 */
internal class ClientHelloGate(
    private val factory: BufferFactory,
) {
    private var hello = HandshakeReassembler(factory)

    fun offer(datagram: ReadBuffer): GateResult {
        val records = DtlsRecord.decodeAll(datagram) ?: return GateResult.Waiting
        try {
            for (record in records) {
                if (record.contentType != ContentType.Handshake || record.epoch != 0) continue
                val result = offerRecord(record)
                if (result is GateResult.Opened) return result
            }
            return GateResult.Waiting
        } finally {
            records.releaseDecodedViews()
        }
    }

    fun close() = hello.close()

    private fun offerRecord(record: DtlsRecord): GateResult {
        val fragments = HandshakeFragment.decodeAll(record.fragment) ?: return GateResult.Waiting
        try {
            for (fragment in fragments) {
                if (fragment.msgType != HandshakeType.ClientHello || fragment.messageSeq != 0) continue
                var result: GateResult = GateResult.Waiting
                hello.offer(fragment, FragmentOrigin.Unauthenticated) { message ->
                    result =
                        try {
                            classify(message)
                        } finally {
                            message.body.freeIfNeeded()
                        }
                }
                if (result is GateResult.Opened) return result
                if (hello.isRetransmission(fragment)) startOver()
            }
            return GateResult.Waiting
        } finally {
            fragments.releaseDecodedViews()
        }
    }

    /** A complete message that is no ClientHello was not the peer's: its number is still to come. */
    private fun startOver() {
        hello.close()
        hello = HandshakeReassembler(factory)
    }

    private fun classify(message: HandshakeMessage): GateResult {
        val parsed = ClientHello.parse(message.body) ?: return GateResult.Waiting
        return try {
            if (parsed.offersDtls13()) GateResult.OffersDtls13(recordOf(message)) else GateResult.OffersDtls12Only(recordOf(message))
        } finally {
            parsed.releaseViews()
        }
    }

    private fun ClientHello.offersDtls13(): Boolean =
        extension(ExtensionType.SupportedVersions)?.let(Tls13Bodies::offersDtls13) == true &&
            extension(ExtensionType.KeyShare)?.let(Tls13Bodies::parseKeyShareClientHello)?.also { it.releaseViews() } != null

    private fun ClientHello.extension(type: ExtensionType): ReadBuffer? = extensions.firstOrNull { it.type == type }?.body

    private fun recordOf(message: HandshakeMessage): ReadBuffer {
        val fragment = factory.allocate(message.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        try {
            message.encodeInto(fragment)
            fragment.resetForRead()
            val record = DtlsRecord(ContentType.Handshake, ProtocolVersion.Dtls12, 0, 0, fragment)
            val out = factory.allocate(record.wireSize.bytes, ByteOrder.BIG_ENDIAN)
            record.encodeInto(out)
            out.resetForRead()
            return out
        } finally {
            fragment.freeIfNeeded()
        }
    }
}

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.Heard
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.releaseDecodedViews
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What a datagram told a server about the ClientHello its handshake begins with. */
internal sealed interface GateResult {
    /** One with a content that has not come before, as a single unfragmented record. [record] is the receiver's to free. */
    sealed interface Hello : GateResult {
        val message: HandshakeMessage
        val arrival: Arrival
        val record: ReadBuffer
    }

    class OffersDtls13(
        override val message: HandshakeMessage,
        override val arrival: Arrival,
        override val record: ReadBuffer,
    ) : Hello

    class OffersDtls12Only(
        override val message: HandshakeMessage,
        override val arrival: Arrival,
        override val record: ReadBuffer,
    ) : Hello

    /** [message], once more; [others] have come beside it. */
    class HeardAgain(
        val message: HandshakeMessage,
        val arrival: Arrival,
        val others: Int,
    ) : GateResult
}

/**
 * Stands before a server until its peer has proven which ClientHello it sent. Each different one that parses is let through, within the limits of
 * [ClearTextMessages], because a damaged copy can come first. Not even one fragment of a large hello (a post-quantum key share needs two
 * datagrams) decides the version.
 */
internal class ClientHelloGate(
    private val factory: BufferFactory,
) {
    private val hellos = ClearTextMessages(factory, MAX_HELLOS) { ClientHello.isWellFormed(it.body) }

    fun offer(
        datagram: ReadBuffer,
        now: Instant,
        deliver: (GateResult) -> Unit,
    ) {
        val records = DtlsRecord.decodeAll(datagram) ?: return
        try {
            for (record in records) {
                if (record.contentType == ContentType.Handshake &&
                    record.epoch == 0
                ) {
                    offerRecord(record, Arrival(record.sequenceNumber, now), deliver)
                }
            }
        } finally {
            records.releaseDecodedViews()
        }
    }

    fun close() = hellos.close()

    private fun offerRecord(
        record: DtlsRecord,
        arrival: Arrival,
        deliver: (GateResult) -> Unit,
    ) {
        val fragments = HandshakeFragment.decodeAll(record.fragment) ?: return
        try {
            for (fragment in fragments) {
                if (fragment.msgType != HandshakeType.ClientHello || fragment.messageSeq != 0) continue
                when (val heard = hellos.offer(fragment)) {
                    Heard.Nothing -> Unit
                    is Heard.Again -> deliver(GateResult.HeardAgain(heard.message, arrival, others = hellos.numbered(0).size - 1))
                    is Heard.ForTheFirstTime -> classify(heard.message, arrival)?.let(deliver)
                }
            }
        } finally {
            fragments.releaseDecodedViews()
        }
    }

    private fun classify(
        message: HandshakeMessage,
        arrival: Arrival,
    ): GateResult.Hello? {
        val parsed = ClientHello.parse(message.body) ?: return null
        return try {
            if (parsed.offersDtls13()) {
                GateResult.OffersDtls13(message, arrival, recordOf(message))
            } else {
                GateResult.OffersDtls12Only(message, arrival, recordOf(message))
            }
        } finally {
            parsed.releaseViews()
        }
    }

    private fun ClientHello.offersDtls13(): Boolean =
        extension(ExtensionType.SupportedVersions)?.let(Tls13Bodies::offersDtls13) == true &&
            extension(ExtensionType.KeyShare)?.let(Tls13Bodies::parseKeyShareClientHello)?.also { it.releaseViews() } != null

    private fun ClientHello.extension(type: ExtensionType): ReadBuffer? = extensions.firstOrNull { it.type == type }?.body

    private companion object {
        /** Each costs a signature or two, and a flight. */
        const val MAX_HELLOS = 3
    }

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

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.wire.Arrival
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

/** Which handshake a ClientHello asks for. */
internal enum class HelloKind { OffersDtls13, OffersDtls12Only }

/**
 * Stands before a server until its peer has proven which ClientHello it sent. Each different one that parses is let through, because a damaged copy
 * can come first; the latest [MAX_HELLOS] are kept ([ClearTextMessages]). Not even one fragment of a large hello (a post-quantum key share needs two
 * datagrams) decides the version.
 */
internal class ClientHelloGate(
    private val factory: BufferFactory,
    private val user: ClearTextMessages.User,
    private val trials: Trials,
) {
    private val hellos = ClearTextMessages(factory, MAX_HELLOS) { ClientHello.isWellFormed(it.body) }

    /** How many different ones are kept. */
    val size: Int get() = hellos.numbered(0).size

    fun offer(
        datagram: ReadBuffer,
        now: Instant,
        deliver: (Heard) -> Unit,
    ) {
        val records = DtlsRecord.decodeAll(datagram) ?: return
        try {
            for (record in records) {
                if (record.contentType == ContentType.Handshake && record.epoch == 0) offerRecord(record, now, deliver)
            }
        } finally {
            records.releaseDecodedViews()
        }
    }

    fun close() = hellos.close()

    private fun offerRecord(
        record: DtlsRecord,
        now: Instant,
        deliver: (Heard) -> Unit,
    ) {
        val fragments = HandshakeFragment.decodeAll(record.fragment) ?: return
        try {
            for (fragment in fragments) {
                if (fragment.msgType != HandshakeType.ClientHello || fragment.messageSeq != 0) continue
                deliver(hellos.offer(fragment, Arrival(record.sequenceNumber, now, trials.rounds), user))
            }
        } finally {
            fragments.releaseDecodedViews()
        }
    }

    fun kindOf(hello: HandshakeMessage): HelloKind {
        val parsed = ClientHello.parse(hello.body) ?: return HelloKind.OffersDtls12Only
        return try {
            if (parsed.offersDtls13()) HelloKind.OffersDtls13 else HelloKind.OffersDtls12Only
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

    /** [message] as a single unfragmented record with the number of [arrival]; the receiver's to free. */
    fun recordOf(
        message: HandshakeMessage,
        arrival: Arrival,
    ): ReadBuffer {
        val fragment = factory.allocate(message.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        try {
            message.encodeInto(fragment)
            fragment.resetForRead()
            val record = DtlsRecord(ContentType.Handshake, ProtocolVersion.Dtls12, 0, arrival.record, fragment)
            val out = factory.allocate(record.wireSize.bytes, ByteOrder.BIG_ENDIAN)
            record.encodeInto(out)
            out.resetForRead()
            return out
        } finally {
            fragment.freeIfNeeded()
        }
    }
}

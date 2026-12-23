package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.RANDOM_BYTES
import com.ditchoom.webrtc.dtls.wire.SrtpProtectionProfile
import com.ditchoom.webrtc.dtls.wire.u8

/** The numbers of the records in clear text. Both versions of one client count with the same, because a peer drops a number it has seen. */
internal class ClearTextNumbers {
    private var next = 0L

    fun take(): Long = next++
}

/** What a DTLS 1.2 client begins with. */
internal sealed interface Beginning {
    /** A hello that offers DTLS 1.2 and nothing else. */
    data object OwnHello : Beginning

    /**
     * The [hello] with which our DTLS 1.3 client offered both versions, which is the server's to choose from (RFC 8446 section 4.2.1). It is out
     * already. It stays the caller's.
     */
    class HelloForBoth(
        val hello: ReadBuffer,
    ) : Beginning
}

/** The parts of a ClientHello that a DTLS 1.2 server needs. A DTLS 1.3 server takes no notice of them. */
internal class HelloForDtls12(
    private val factory: BufferFactory,
) {
    fun extensions(): List<Extension> =
        listOf(
            body(EC_POINT_FORMATS_BYTES, ExtensionType.EcPointFormats) {
                it.writeByte(1) // list length
                it.writeByte(0) // uncompressed
            },
            body(0, ExtensionType.ExtendedMasterSecret) {},
            // RFC 5746: a server that requires secure renegotiation (OpenSSL) accepts the hello. One zero byte: an initial handshake.
            body(1, ExtensionType.RenegotiationInfo) { it.writeByte(0) },
            // RFC 5764 section 4.1.2: every WebRTC peer negotiates DTLS-SRTP, and a strict server expects it.
            body(2 + SRTP_PROFILES.size * 2 + 1, ExtensionType.UseSrtp) {
                it.writeShort((SRTP_PROFILES.size * 2).toShort())
                for (profile in SRTP_PROFILES) it.writeShort(profile.toShort())
                it.writeByte(0) // srtp_mki<0..255> = empty
            },
        )

    private inline fun body(
        size: Int,
        type: ExtensionType,
        write: (WriteBuffer) -> Unit,
    ): Extension {
        val buffer = factory.allocate(maxOf(size, 1).bytes, ByteOrder.BIG_ENDIAN)
        write(buffer)
        buffer.resetForRead()
        if (size == 0) buffer.setLimit(0)
        return Extension(type, buffer)
    }

    companion object {
        val CIPHER_SUITE = CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256

        /** Of a hello that offers DTLS 1.2, with the two that name groups and signatures. */
        val EXTENSIONS =
            setOf(
                ExtensionType.SupportedGroups,
                ExtensionType.SignatureAlgorithms,
                ExtensionType.EcPointFormats,
                ExtensionType.ExtendedMasterSecret,
                ExtensionType.RenegotiationInfo,
                ExtensionType.UseSrtp,
            )

        /** The DTLS-SRTP profiles we negotiate, most preferred first. */
        val SRTP_PROFILES = listOf(SrtpProtectionProfile.AeadAes128Gcm.value, SrtpProtectionProfile.Aes128CmHmacSha1_80.value)

        private const val EC_POINT_FORMATS_BYTES = 2
    }
}

/**
 * Whether [random] is of a server that speaks DTLS 1.3 and answers in a lower version: it writes "DOWNGRD" and 01 or 00 over the end of its
 * random (RFC 8446 section 4.1.3).
 */
internal fun carriesDowngradeSentinel(random: ReadBuffer): Boolean {
    if (random.remaining() != RANDOM_BYTES) return false
    val last = random.position() + RANDOM_BYTES - 1
    val base = last - DOWNGRADE_SENTINEL_PREFIX.size
    return DOWNGRADE_SENTINEL_PREFIX.indices.all { random.u8(base + it) == DOWNGRADE_SENTINEL_PREFIX[it] } &&
        random.u8(last) <= 1
}

/** "DOWNGRD". */
private val DOWNGRADE_SENTINEL_PREFIX = listOf(0x44, 0x4F, 0x57, 0x4E, 0x47, 0x52, 0x44)

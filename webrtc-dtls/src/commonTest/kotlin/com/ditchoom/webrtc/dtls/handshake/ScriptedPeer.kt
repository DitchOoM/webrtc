package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.EcdsaSignatureEncoding
import com.ditchoom.buffer.crypto.KeyAgreementCurve
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.SignatureSupport
import com.ditchoom.buffer.crypto.ecdsaSignatureEncoding
import com.ditchoom.buffer.crypto.ecdsaSignatureToDer
import com.ditchoom.buffer.crypto.signatures
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.crypto.Dtls12RecordProtection
import com.ditchoom.webrtc.dtls.crypto.Dtls13RecordProtection
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.crypto.Tls12KeySchedule
import com.ditchoom.webrtc.dtls.crypto.Tls13KeySchedule
import com.ditchoom.webrtc.dtls.wire.CertificateMessage
import com.ditchoom.webrtc.dtls.wire.CertificateVerify
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.ClientKeyExchange
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.HelloVerifyRequest
import com.ditchoom.webrtc.dtls.wire.NamedGroup
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.ServerHello
import com.ditchoom.webrtc.dtls.wire.ServerKeyExchange
import com.ditchoom.webrtc.dtls.wire.SignatureSchemeId
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.writeU24
import com.ditchoom.webrtc.dtls.wire.writeView

/**
 * A peer that sends the messages a test asks for, in that order. Each one goes into its own transcript, so its signatures and
 * Finished values fit the sequence it sent.
 */
internal abstract class ScriptedPeer(
    dtls13: Boolean,
    protected val identity: SelfSignedCertificate,
) {
    protected val factory: BufferFactory = BufferFactory.managed()
    protected val transcript = TranscriptHash(factory, dtls13)
    protected var messageSeq = 0
    private var epoch0Seq = 0L

    protected fun next(
        type: HandshakeType,
        body: ReadBuffer,
    ): ReadBuffer {
        val message = HandshakeMessage(type, messageSeq++, body)
        transcript.append(message)
        val wire = factory.allocate(message.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        message.encodeInto(wire)
        wire.resetForRead()
        return wire
    }

    fun plainRecord(
        type: ContentType,
        fragment: ReadBuffer,
        epoch: Int = 0,
        seq: Long = epoch0Seq++,
    ): ReadBuffer {
        val record = DtlsRecord(type, ProtocolVersion.Dtls12, epoch, seq, fragment)
        val out = factory.allocate(record.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        record.encodeInto(out)
        out.resetForRead()
        return out
    }

    protected fun plain(
        type: HandshakeType,
        body: ReadBuffer,
    ): ReadBuffer = plainRecord(ContentType.Handshake, next(type, body))

    protected fun body(block: (WriteBuffer) -> Unit): ReadBuffer {
        val b = factory.allocate(4096.bytes, ByteOrder.BIG_ENDIAN)
        block(b)
        b.resetForRead()
        return b
    }

    fun bytes(vararg v: Int): ReadBuffer = body { b -> v.forEach { b.writeByte(it.toByte()) } }

    protected fun random(fill: Int): ReadBuffer = bytes(*IntArray(32) { (it * 7 + fill) and 0xFF })

    protected fun copyOf(src: ReadBuffer): ReadBuffer {
        val p = src.position()
        return body { it.write(src) }.also { src.position(p) }
    }

    protected fun sign(message: ReadBuffer): ReadBuffer {
        val ops = (CryptoCapabilities.signatures(SignatureScheme.EcdsaP256) as SignatureSupport.Blocking).ops
        val raw = ops.signBlocking(identity.signingKey, message)
        return if (ecdsaSignatureEncoding == EcdsaSignatureEncoding.Der) raw else ecdsaSignatureToDer(SignatureScheme.EcdsaP256, raw)
    }

    protected fun certificateVerifyBody(signed: ReadBuffer): ReadBuffer =
        body { CertificateVerify(SignatureSchemeId.EcdsaSecp256r1Sha256, sign(signed)).bodyInto(it) }

    protected fun messagesOf(handshakeBytes: ReadBuffer): List<HandshakeMessage> =
        HandshakeFragment.decodeAll(handshakeBytes).orEmpty().map { HandshakeMessage(it.msgType, it.messageSeq, copyOf(it.fragmentBody)) }
}

/** DTLS 1.3 in either role. */
internal class ScriptedPeer13(
    private val role: DtlsRole,
    identity: SelfSignedCertificate,
) : ScriptedPeer(dtls13 = true, identity) {
    private val schedule = Tls13KeySchedule(factory)
    private val ecdhe = EcdheKeyExchange.generate(KeyAgreementCurve.P256)
    private var epoch2Seq = 0L
    private var epoch3Seq = 0L
    private lateinit var handshakeProtection: Dtls13RecordProtection
    private lateinit var applicationProtection: Dtls13RecordProtection
    private lateinit var ownSecret: ReadBuffer
    private lateinit var master: ReadBuffer

    fun clientHello(
        point: ReadBuffer = ecdhe.localPublicPoint,
        padding: Int = 0,
    ): ReadBuffer =
        plain(
            HandshakeType.ClientHello,
            body {
                ClientHello(
                    ProtocolVersion.Dtls12,
                    random(1),
                    bytes(),
                    bytes(),
                    listOf(CipherSuiteId.TlsAes128GcmSha256),
                    listOf(
                        Tls13Bodies.supportedGroupsClientHello(listOf(NamedGroup.Secp256r1), factory),
                        Tls13Bodies.supportedVersionsClientHello(factory),
                        Extension(ExtensionType(21), bytes(*IntArray(padding))),
                        Tls13Bodies.keyShareClientHello(NamedGroup.Secp256r1, point, factory),
                    ),
                ).bodyInto(it)
            },
        )

    fun serverHello(
        point: ReadBuffer = ecdhe.localPublicPoint,
        suite: CipherSuiteId = CipherSuiteId.TlsAes128GcmSha256,
    ): ReadBuffer =
        plain(
            HandshakeType.ServerHello,
            body {
                ServerHello(
                    ProtocolVersion.Dtls12,
                    random(2),
                    bytes(),
                    suite,
                    listOf(
                        Tls13Bodies.supportedVersionsServerHello(factory),
                        Tls13Bodies.keyShareServerHello(NamedGroup.Secp256r1, point, factory),
                    ),
                ).bodyInto(it)
            },
        )

    /** Asks for a cookie and nothing else when [extensions] has one, after [receiveClientHello]. */
    fun helloRetryRequest(
        vararg extensions: Extension,
        suite: CipherSuiteId = CipherSuiteId.TlsAes128GcmSha256,
        sessionId: ReadBuffer = bytes(),
    ): ReadBuffer {
        transcript.collapseToMessageHash()
        return plain(
            HandshakeType.ServerHello,
            body {
                ServerHello(
                    ProtocolVersion.Dtls12,
                    Tls13Bodies.helloRetryRandom(factory),
                    sessionId,
                    suite,
                    listOf(Tls13Bodies.supportedVersionsServerHello(factory)) + extensions,
                ).bodyInto(it)
            },
        )
    }

    /** Take the endpoint's ClientHello into the transcript; answer with [serverHello], then call [deriveFrom]. */
    fun receiveClientHello(datagram: ReadBuffer): ReadBuffer {
        val message = messagesOf(DtlsRecord.decodeAll(datagram)!!.single().fragment).single()
        transcript.append(message)
        val hello = ClientHello.parse(message.body)!!
        return copyOf(Tls13Bodies.parseKeyShareClientHello(hello.extensions.first { it.type == ExtensionType.KeyShare }.body)!!.point)
    }

    /** Take the endpoint's whole server flight into the transcript and derive every key. */
    fun receiveServerFlight(records: List<ReadBuffer>) {
        val hello = messagesOf(DtlsRecord.decodeAll(records.first())!!.single().fragment).single()
        transcript.append(hello)
        val sh = ServerHello.parse(hello.body)!!
        deriveFrom(copyOf(Tls13Bodies.parseKeyShareServerHello(sh.extensions.first { it.type == ExtensionType.KeyShare }.body)!!.point))
        for (record in records.drop(1)) {
            val opened = handshakeProtection.open(record, record.position(), record.limit())!!
            messagesOf(opened.content).forEach(transcript::append)
        }
        deriveApplication()
    }

    fun deriveFrom(peerPoint: ReadBuffer) {
        val handshake = schedule.handshakeSecret(schedule.earlySecret(), ecdhe.premasterSecret(peerPoint))
        val hash = transcript.currentSha256()
        val client = schedule.deriveSecret(handshake, Tls13KeySchedule.CLIENT_HANDSHAKE_LABEL, hash)
        val server = schedule.deriveSecret(handshake, Tls13KeySchedule.SERVER_HANDSHAKE_LABEL, hash)
        ownSecret = if (role == DtlsRole.Client) client else server
        handshakeProtection =
            Dtls13RecordProtection.fromTrafficSecrets(schedule, ownSecret, if (role == DtlsRole.Client) server else client, factory)
        master = schedule.masterSecret(handshake)
    }

    fun deriveApplication() {
        val hash = transcript.currentSha256()
        val client = schedule.deriveSecret(master, Tls13KeySchedule.CLIENT_APPLICATION_LABEL, hash)
        val server = schedule.deriveSecret(master, Tls13KeySchedule.SERVER_APPLICATION_LABEL, hash)
        applicationProtection =
            Dtls13RecordProtection.fromTrafficSecrets(
                schedule,
                if (role == DtlsRole.Client) client else server,
                if (role == DtlsRole.Client) server else client,
                factory,
            )
    }

    private fun sealed(handshake: ReadBuffer): ReadBuffer = sealedInHandshake(ContentType.Handshake, handshake)

    fun sealedInHandshake(
        type: ContentType,
        content: ReadBuffer,
    ): ReadBuffer = handshakeProtection.seal(content, type.value, EPOCH_HANDSHAKE, epoch2Seq++)

    fun sealedApplication(
        type: ContentType,
        content: ReadBuffer,
    ): ReadBuffer = applicationProtection.seal(content, type.value, EPOCH_APPLICATION, epoch3Seq++)

    fun encryptedExtensions(): ReadBuffer = sealed(next(HandshakeType.EncryptedExtensions, Tls13Bodies.encryptedExtensionsEmpty(factory)))

    fun certificateRequest(): ReadBuffer = sealed(next(HandshakeType.CertificateRequest, Tls13Bodies.certificateRequest13Body(factory)))

    fun certificate(der: ReadBuffer = identity.derEncoded): ReadBuffer =
        sealed(next(HandshakeType.Certificate, body { Tls13Bodies.certificate13Body(der, it) }))

    /** The same certificate with [extraBytes] of further chain behind it, in fragments of [fragmentBytes], last one first. */
    fun longCertificateChain(
        extraBytes: Int,
        fragmentBytes: Int,
    ): List<ReadBuffer> {
        val der = identity.derEncoded
        val body = factory.allocate((der.remaining() + extraBytes + 20).bytes, ByteOrder.BIG_ENDIAN)
        body.writeByte(0)
        body.writeU24(5 + der.remaining() + 5 + extraBytes)
        body.writeU24(der.remaining())
        body.writeView(der)
        body.writeShort(0)
        body.writeU24(extraBytes)
        repeat(extraBytes) { body.writeByte(it.toByte()) }
        body.writeShort(0)
        body.resetForRead()
        val message = next(HandshakeType.Certificate, body)
        val length = message.remaining() - HandshakeMessage.HEADER_BYTES
        return (0 until length step fragmentBytes)
            .map { offset ->
                val size = minOf(fragmentBytes, length - offset)
                val fragment = factory.allocate((HandshakeMessage.HEADER_BYTES + size).bytes, ByteOrder.BIG_ENDIAN)
                for (i in 0 until 6) fragment.writeByte(message.get(i))
                fragment.writeU24(offset)
                fragment.writeU24(size)
                for (i in 0 until size) fragment.writeByte(message.get(HandshakeMessage.HEADER_BYTES + offset + i))
                fragment.resetForRead()
                sealed(fragment)
            }.reversed()
    }

    fun certificateVerify(): ReadBuffer = sealed(next(HandshakeType.CertificateVerify, certificateVerifyBody(signedContent())))

    fun finished(): ReadBuffer = sealed(next(HandshakeType.Finished, schedule.verifyData(ownSecret, transcript.currentSha256())))

    /** A Finished over another conversation than this one. */
    fun falseFinished(): ReadBuffer = sealed(next(HandshakeType.Finished, schedule.verifyData(ownSecret, random(9))))

    /** The same three messages, but in clear text records. */
    fun plaintextCertificate(): ReadBuffer =
        plain(HandshakeType.Certificate, body { Tls13Bodies.certificate13Body(identity.derEncoded, it) })

    fun plaintextCertificateVerify(): ReadBuffer = plain(HandshakeType.CertificateVerify, certificateVerifyBody(signedContent()))

    fun plaintextFinished(): ReadBuffer = plain(HandshakeType.Finished, schedule.verifyData(ownSecret, transcript.currentSha256()))

    private fun signedContent(): ReadBuffer {
        val context = if (role == DtlsRole.Client) "TLS 1.3, client CertificateVerify" else "TLS 1.3, server CertificateVerify"
        val hash = transcript.currentSha256()
        return body { b ->
            repeat(64) { b.writeByte(0x20) }
            context.forEach { b.writeByte(it.code.toByte()) }
            b.writeByte(0)
            b.write(hash)
        }
    }

    private companion object {
        const val EPOCH_HANDSHAKE = 2
        const val EPOCH_APPLICATION = 3
    }
}

/** DTLS 1.2 in either role, always with the extended master secret. */
internal class ScriptedPeer12(
    private val role: DtlsRole,
    identity: SelfSignedCertificate,
    private val group: NamedGroup = NamedGroup.Secp256r1,
) : ScriptedPeer(dtls13 = false, identity) {
    private val schedule = Tls12KeySchedule(factory)
    private val ecdhe = EcdheKeyExchange.generate(if (group == NamedGroup.X25519) KeyAgreementCurve.X25519 else KeyAgreementCurve.P256)
    private var epoch1Seq = 0L
    private var clientRandom = random(1)
    private var serverRandom = random(2)
    private var peerPoint: ReadBuffer = ecdhe.localPublicPoint
    private var master: ReadBuffer = bytes(*IntArray(48))
    private var protection: Dtls12RecordProtection = protectionFrom(master)

    private val emsExtension get() = Extension(ExtensionType.ExtendedMasterSecret, bytes())

    fun clientHello(extendedMasterSecret: Boolean = true): ReadBuffer =
        plain(
            HandshakeType.ClientHello,
            body {
                ClientHello(
                    ProtocolVersion.Dtls12,
                    clientRandom,
                    bytes(),
                    bytes(),
                    listOf(CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256),
                    if (extendedMasterSecret) listOf(emsExtension) else emptyList(),
                ).bodyInto(it)
            },
        )

    fun receiveClientHello(datagram: ReadBuffer) {
        val message = messagesOf(DtlsRecord.decodeAll(datagram)!!.single().fragment).single()
        transcript.append(message)
        clientRandom = copyOf(ClientHello.parse(message.body)!!.random)
    }

    fun receiveServerFlight(records: List<ReadBuffer>) {
        for (message in records.flatMap { messagesOf(DtlsRecord.decodeAll(it)!!.single().fragment) }) {
            transcript.append(message)
            when (message.msgType) {
                HandshakeType.ServerHello -> serverRandom = copyOf(ServerHello.parse(message.body)!!.random)
                HandshakeType.ServerKeyExchange -> peerPoint = copyOf(ServerKeyExchange.parse(message.body)!!.publicPoint)
                else -> Unit
            }
        }
    }

    /** Take the endpoint's Certificate, ClientKeyExchange, CertificateVerify and Finished. */
    fun receiveClientFlight(records: List<ReadBuffer>) {
        for (record in records.flatMap { DtlsRecord.decodeAll(it)!! }) {
            if (record.contentType != ContentType.Handshake) continue
            val content =
                if (record.epoch == 0) {
                    record.fragment
                } else {
                    protection.open(record.fragment, record.epoch, record.sequenceNumber, ContentType.Handshake.value, DTLS12)!!
                }
            for (message in messagesOf(content)) {
                transcript.append(message)
                if (message.msgType == HandshakeType.ClientKeyExchange) {
                    peerPoint = copyOf(ClientKeyExchange.parse(message.body)!!.publicPoint)
                    derive()
                }
            }
        }
    }

    fun derive() {
        master = schedule.masterSecret(ecdhe.premasterSecret(peerPoint), transcript.currentSha256())
        protection = protectionFrom(master)
    }

    private fun protectionFrom(master: ReadBuffer) =
        Dtls12RecordProtection.fromKeyBlock(
            schedule.keyBlock(master, serverRandom, clientRandom, Dtls12RecordProtection.KEY_BLOCK_BYTES),
            client = role == DtlsRole.Client,
            factory,
        )

    /** Asks for [cookie]. It takes the number 0, and is no part of the transcript (RFC 6347 section 4.2.1). */
    fun helloVerifyRequest(
        cookie: ReadBuffer,
        bytesBehind: Int = 0,
    ): ReadBuffer {
        val body =
            body {
                HelloVerifyRequest(ProtocolVersion(0xFEFF), cookie).bodyInto(it)
                repeat(bytesBehind) { _ -> it.writeByte(0) }
            }
        val message = HandshakeMessage(HandshakeType.HelloVerifyRequest, 0, body)
        val wire = factory.allocate(message.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        message.encodeInto(wire)
        wire.resetForRead()
        messageSeq = 1
        return plainRecord(ContentType.Handshake, wire)
    }

    /** As a server that speaks DTLS 1.3 has to do it in 1.2 (RFC 8446 section 4.1.3). */
    fun stampRandom() {
        serverRandom = bytes(*IntArray(24) { it }, 0x44, 0x4F, 0x57, 0x4E, 0x47, 0x52, 0x44, 0x01)
    }

    fun serverHello(
        vararg more: Extension,
        extendedMasterSecret: Boolean = true,
    ): ReadBuffer =
        plain(
            HandshakeType.ServerHello,
            body {
                ServerHello(
                    ProtocolVersion.Dtls12,
                    serverRandom,
                    bytes(),
                    CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256,
                    (if (extendedMasterSecret) listOf(emsExtension) else emptyList()) + more,
                ).bodyInto(it)
            },
        )

    fun certificate(der: ReadBuffer = identity.derEncoded): ReadBuffer =
        plain(HandshakeType.Certificate, body { CertificateMessage(listOf(der)).bodyInto(it) })

    fun serverKeyExchange(): ReadBuffer {
        val unsigned =
            ServerKeyExchange(group, ecdhe.localPublicPoint, SignatureSchemeId.EcdsaSecp256r1Sha256, bytes())
        val signed =
            body {
                it.write(copyOf(clientRandom))
                it.write(copyOf(serverRandom))
                unsigned.serverEcdhParamsInto(it)
            }
        val signedExchange =
            ServerKeyExchange(group, ecdhe.localPublicPoint, SignatureSchemeId.EcdsaSecp256r1Sha256, sign(signed))
        return plain(HandshakeType.ServerKeyExchange, body(signedExchange::bodyInto))
    }

    fun certificateRequest(): ReadBuffer = plain(HandshakeType.CertificateRequest, bytes(1, 64, 0, 2, 4, 3, 0, 0))

    fun serverHelloDone(): ReadBuffer = plain(HandshakeType.ServerHelloDone, bytes())

    /** ClientKeyExchange; an honest peer derives its keys right here. */
    fun clientKeyExchange(point: ReadBuffer = ecdhe.localPublicPoint): ReadBuffer =
        plain(HandshakeType.ClientKeyExchange, body { ClientKeyExchange(point).bodyInto(it) }).also { derive() }

    fun certificateVerify(): ReadBuffer = plain(HandshakeType.CertificateVerify, certificateVerifyBody(transcript.currentBytes()))

    fun finished(): ReadBuffer {
        val label = if (role == DtlsRole.Client) Tls12KeySchedule.CLIENT_FINISHED_LABEL else Tls12KeySchedule.SERVER_FINISHED_LABEL
        return sealed(ContentType.Handshake, next(HandshakeType.Finished, schedule.verifyData(master, label, transcript.currentSha256())))
    }

    /** A Finished over another conversation than this one. */
    fun falseFinished(): ReadBuffer {
        val label = if (role == DtlsRole.Client) Tls12KeySchedule.CLIENT_FINISHED_LABEL else Tls12KeySchedule.SERVER_FINISHED_LABEL
        return sealed(ContentType.Handshake, next(HandshakeType.Finished, schedule.verifyData(master, label, random(9))))
    }

    /** A correct Finished in a clear text record. */
    fun plaintextFinished(): ReadBuffer {
        val label = if (role == DtlsRole.Client) Tls12KeySchedule.CLIENT_FINISHED_LABEL else Tls12KeySchedule.SERVER_FINISHED_LABEL
        return plain(HandshakeType.Finished, schedule.verifyData(master, label, transcript.currentSha256()))
    }

    fun sealed(
        type: ContentType,
        content: ReadBuffer,
    ): ReadBuffer {
        val seq = epoch1Seq++
        return plainRecord(type, protection.seal(content, 1, seq, type.value, DTLS12), epoch = 1, seq = seq)
    }

    private companion object {
        const val DTLS12 = 0xFEFD
    }
}

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.EcdsaSignatureEncoding
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.ecdsaSignatureEncoding
import com.ditchoom.buffer.crypto.ecdsaSignatureToDer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.DtlsVersion
import com.ditchoom.webrtc.dtls.crypto.Dtls12RecordProtection
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.crypto.Tls12KeySchedule
import com.ditchoom.webrtc.dtls.wire.CertificateMessage
import com.ditchoom.webrtc.dtls.wire.CertificateVerify
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.ClientKeyExchange
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.FragmentOrigin
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeReassembler
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.HeldRecords
import com.ditchoom.webrtc.dtls.wire.NamedGroup
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.ServerHello
import com.ditchoom.webrtc.dtls.wire.ServerKeyExchange
import com.ditchoom.webrtc.dtls.wire.SignatureSchemeId
import com.ditchoom.webrtc.dtls.wire.SrtpProtectionProfile
import com.ditchoom.webrtc.dtls.wire.TlsAlert
import com.ditchoom.webrtc.dtls.wire.releaseDecodedViews
import com.ditchoom.webrtc.dtls.wire.u16
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The sans-io DTLS 1.2 handshake state machine for `TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256` (RFC 6347 +
 * RFC 5246 + RFC 8422) — the pure-Kotlin core the [com.ditchoom.webrtc.dtls.DtlsEngine] drives. Caller
 * clocked (`now`), no coroutine, no I/O, no wall clock; the driver feeds it inbound datagrams and
 * a virtual clock and puts the returned records on the wire.
 *
 * WebRTC is **mutually authenticated** (RFC 8827: each peer presents a certificate and both fingerprints
 * are in the SDP), so both sides send a Certificate + CertificateVerify. Flights (the server skips the
 * optional stateless-cookie HelloVerifyRequest, and the client does not answer one: no WebRTC peer asks for it):
 * ```
 *   client → ClientHello
 *   server → ServerHello, Certificate, ServerKeyExchange, CertificateRequest, ServerHelloDone
 *   client → Certificate, ClientKeyExchange, CertificateVerify, [ChangeCipherSpec], Finished
 *   server → [ChangeCipherSpec], Finished
 * ```
 * Uses the RFC 7627 extended master secret when both peers advertise it. The record layer is plaintext
 * in epoch 0 and AES-128-GCM in epoch 1 (from the ChangeCipherSpec on).
 */
internal class Dtls12Handshake(
    private val config: DtlsConfig,
    private val role: DtlsRole,
    // The engine's long-lived identity: generated once at [DtlsEngine] construction (so its
    // fingerprint is readable before the role is known) and reused for every handshake attempt. The
    // engine owns its lifecycle, so this class never closes it.
    private val certificate: SelfSignedCertificate,
) : DtlsHandshakeFsm {
    private val factory: BufferFactory = config.bufferFactory
    private val random = config.random
    private val keySchedule = Tls12KeySchedule(factory)
    private val reassembler = HandshakeReassembler(factory)
    private val transcript = TranscriptHash(factory)

    /** A Finished that overtook the message its keys come from. */
    private val held = HeldRecords(factory)

    private val ecdhe: EcdheKeyExchange = EcdheKeyExchange.generate()

    private var phase: Dtls12Phase = Dtls12Phase.NotStarted

    /**
     * Our hello random. RFC 8446 §4.1.3 downgrade protection: a server that CAN speak DTLS 1.3 but is negotiating 1.2
     * stamps the last 8 bytes with the "DOWNGRD\x01" sentinel, so a 1.3-capable client that offered 1.3 can detect an
     * attacker who stripped that offer.
     */
    private val localRandom: ReadBuffer =
        randomBytes(RANDOM_BYTES).let { random ->
            if (role == DtlsRole.Server && config.enableDtls13) {
                stampDowngradeSentinel(random).also { random.freeIfNeeded() }
            } else {
                random
            }
        }

    // ── record send state: monotonic seq per epoch (retransmits reuse epochs, get fresh seqs) ─────
    private var epoch0Seq = 0L
    private var epoch1Seq = 0L

    private var sendMsgSeq = 0
    private var closed = false

    // ── retransmission (RFC 6347 §4.2.4): last flight + a backoff timer ───────────────────────────
    private var lastFlight: List<FlightItem>? = null
    private val timer = RetransmitTimer()

    // Set within one onDatagram when a handshake record arrives AFTER we reached Established — the peer is
    // still handshaking and retransmitting, i.e. our final flight was lost (in DTLS 1.2 the SERVER sends the
    // last flight, so this is the server side). RFC 6347 §4.2.4: retain + retransmit the last flight, else a
    // lost final flight deadlocks. onDatagram re-emits lastFlight when this is set.
    private var peerRetransmitAfterEstablished = false

    // The clock instant of our most recent post-Established last-flight retransmit. Rate-limits that
    // response (below) to at most once per the timer's initial interval so two finished peers cannot echo each other's
    // re-sent flights forever: a genuinely lost final flight draws the peer's timer-spaced (≥ 1 s) retransmit
    // — each still answered — but the peer's immediate echo of our own re-send (sub-RTT ≪ 1 s) is suppressed,
    // so the mutual handshake-record storm dies after one exchange instead of starving the SCTP handshake
    // riding above (the impaired-lane stall the DTLS+SCTP repro caught).
    private var lastEstablishedResendAt: Instant? = null

    /** One record of a flight, kept for retransmission; [payload] is the flight's to free. */
    private sealed interface FlightItem {
        val payload: ReadBuffer

        class Plain(
            val contentType: ContentType,
            override val payload: ReadBuffer,
        ) : FlightItem

        class Protected(
            override val payload: ReadBuffer,
            val protection: Dtls12RecordProtection,
        ) : FlightItem
    }

    // ── public sans-io surface (mirrors DtlsEngine) ──────────────────────────────────────────────

    override fun start(now: Instant): DtlsStep {
        check(phase == Dtls12Phase.NotStarted) { "start() called twice" }
        val out = mutableListOf<ReadBuffer>()
        when (role) {
            DtlsRole.Client -> {
                beginClientHelloFlight(out, now)
                phase = Dtls12Phase.AwaitServerHello
            }
            DtlsRole.Server -> phase = Dtls12Phase.AwaitClientHello
        }
        return step(out, emptyList())
    }

    override fun onDatagram(
        datagram: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        if (phase is Dtls12Phase.Ended) return step(emptyList(), emptyList())
        val out = mutableListOf<ReadBuffer>()
        val appData = mutableListOf<ReadBuffer>()
        peerRetransmitAfterEstablished = false
        processRecords(datagram, out, appData, now)
        if (protection() != null) held.release { processRecords(it, out, appData, now) }
        // Retransmit our last flight if the peer is still handshaking after we established (RFC 6347 §4.2.4),
        // rate-limited to once per the timer's initial interval so two finished peers don't echo forever (see the field).
        if (peerRetransmitAfterEstablished && phase is Dtls12Phase.Established) {
            val last = lastEstablishedResendAt
            if (last == null || now - last >= timer.initial) {
                lastFlight?.let { flight ->
                    for (item in flight) out += emit(item)
                    lastEstablishedResendAt = now
                }
            }
        }
        // Keep our retransmit timer armed while still handshaking with an unacked flight: the timer
        // (after processing) drops it, so a PARTIAL peer flight would otherwise leave us with progress but no
        // timer — we would stop retransmitting and deadlock on a lost final message. Reset to the initial
        // interval since new handshake bytes are genuine progress.
        if (isHandshaking() && lastFlight != null && timer.deadline == null) {
            timer.restart(now)
        }
        return step(out, appData)
    }

    private fun processRecords(
        datagram: ReadBuffer,
        out: MutableList<ReadBuffer>,
        appData: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val records = DtlsRecord.decodeAll(datagram) ?: return
        // Each `rec.fragment` is a view over `datagram` — a reference on a pooled chunk, and this loop's to
        // return.
        try {
            var start = datagram.position()
            for (rec in records) {
                val end = start + rec.wireSize
                when (rec.contentType) {
                    ContentType.Handshake ->
                        if (rec.epoch == EPOCH_1 && isHandshaking() && protection() == null) {
                            held.hold(datagram, start, end)
                        } else {
                            processHandshakeRecord(rec, out, now)
                        }
                    ContentType.ApplicationData -> openApplicationData(rec)?.let { appData += it }
                    ContentType.Alert -> onAlert(rec)
                    else -> Unit // ChangeCipherSpec (the epoch is in each record's own header), or an unknown type
                }
                if (phase is Dtls12Phase.Ended) break
                start = end
            }
        } finally {
            records.releaseDecodedViews()
        }
    }

    override fun onTimeout(now: Instant): DtlsStep {
        if (!isHandshaking()) return step(emptyList(), emptyList())
        val deadline = timer.deadline ?: return step(emptyList(), emptyList())
        if (now < deadline) return step(emptyList(), emptyList())
        val flight = lastFlight ?: return step(emptyList(), emptyList())
        val out = flight.map { emit(it) }.toMutableList()
        timer.repeated(now)
        return step(out, emptyList())
    }

    override fun sealApplicationData(
        applicationData: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        val established = phase as? Dtls12Phase.Established ?: return step(emptyList(), emptyList())
        val seq = epoch1Seq++
        val fragment = established.keys.protection.seal(applicationData, EPOCH_1, seq, ContentType.ApplicationData.value, DTLS12)
        val record = DtlsRecord(ContentType.ApplicationData, ProtocolVersion.Dtls12, EPOCH_1, seq, fragment)
        return try {
            step(listOf(encode(record)), emptyList())
        } finally {
            // `encode` copies the fragment into the record buffer; nothing retransmits application data.
            fragment.freeIfNeeded()
        }
    }

    /**
     * Begin an orderly close: queue a `close_notify` alert (encrypted once we have keys) and transition
     * to [DtlsState.Closed]. Best-effort per RFC 6347 §4.1 — DTLS does not wait for the peer's reply.
     */
    override fun beginClose(now: Instant): DtlsStep {
        if (phase is Dtls12Phase.Ended) return DtlsStep(emptyList(), emptyList(), DtlsState.Closed)
        val out = mutableListOf<ReadBuffer>()
        (phase as? Dtls12Phase.Established)?.let { established ->
            val alert =
                buildBody {
                    it.writeByte(1) // level = warning
                    it.writeByte(0) // description = close_notify
                }
            val seq = epoch1Seq++
            val fragment = established.keys.protection.seal(alert, EPOCH_1, seq, ContentType.Alert.value, DTLS12)
            out += encode(DtlsRecord(ContentType.Alert, ProtocolVersion.Dtls12, EPOCH_1, seq, fragment))
            // Both are spent: `seal` copies the plaintext rather than consuming it (the flight path
            // re-seals the same payload per retransmit, so it cannot), and `encode` copies the sealed
            // fragment into the record. Nothing retransmits a close_notify.
            alert.freeIfNeeded()
            fragment.freeIfNeeded()
        }
        end(DtlsState.Closed)
        return step(out, emptyList())
    }

    override fun nextDeadline(now: Instant): Instant? = if (isHandshaking()) timer.deadline else null

    override fun exportKeyingMaterial(
        label: String,
        context: ReadBuffer?,
        length: Int,
    ): ReadBuffer? {
        val keys = (phase as? Dtls12Phase.Established)?.keys ?: return null
        return keySchedule.exportKeyingMaterial(
            keys.master,
            label,
            clientRandom(keys.hellos),
            serverRandom(keys.hellos),
            context,
            length,
        )
    }

    /**
     * Release everything this FSM holds — key material, retained handshake artifacts, the transcript, the
     * reassembler's partial messages, and the last flight kept for retransmission. Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        ecdhe.close()
        phase.release()
        phase = Dtls12Phase.Ended(DtlsState.Closed)
        localRandom.freeIfNeeded()
        lastFlight?.forEach { it.payload.freeIfNeeded() }
        lastFlight = null
        transcript.close()
        reassembler.close()
        held.close()
    }

    private fun clientRandom(hellos: Hellos): ReadBuffer = if (role == DtlsRole.Client) localRandom else hellos.peerRandom

    private fun serverRandom(hellos: Hellos): ReadBuffer = if (role == DtlsRole.Server) localRandom else hellos.peerRandom

    // ── handshake record processing ──────────────────────────────────────────────────────────────

    private fun processHandshakeRecord(
        record: DtlsRecord,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        when (record.epoch) {
            // A view the caller (`onDatagram`) already owes.
            EPOCH_0 -> processHandshakeBytes(record.fragment, FragmentOrigin.Unauthenticated, out, now)
            EPOCH_1 -> {
                // The AEAD's OWN output buffer, this method's to free. Undecryptable, or before keys: dropped (RFC 6347).
                val decrypted = protection()?.open(record, ContentType.Handshake) ?: return
                try {
                    processHandshakeBytes(decrypted, FragmentOrigin.Authenticated, out, now)
                } finally {
                    decrypted.freeIfNeeded()
                }
            }
            else -> Unit // there is no third epoch without renegotiation
        }
    }

    private fun processHandshakeBytes(
        handshakeBytes: ReadBuffer,
        origin: FragmentOrigin,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val fragments = HandshakeFragment.decodeAll(handshakeBytes) ?: return
        // Each fragment body is a `sliceOf` the record — a BORROW, and on a pooled buffer a reference. The
        // reassembler copies it, so the borrow is spent the moment `offer` returns; releasing it is what
        // stops one inbound handshake message pinning one chunk for good.
        try {
            processFragments(fragments, origin, out, now)
        } finally {
            fragments.releaseDecodedViews()
        }
    }

    private fun processFragments(
        fragments: List<HandshakeFragment>,
        origin: FragmentOrigin,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        for (fragment in fragments) {
            if (!isAdmissible(fragment, origin)) continue
            reassembler.offer(fragment, origin) { message ->
                // The body is this block's to free (see HandshakeReassembler.offer). Everything a handler keeps past
                // the call it has COPIED, so this is the message's last reader, also after the handshake ended.
                try {
                    timer.answered(now)
                    handle(message, out, now)
                } finally {
                    message.body.freeIfNeeded()
                }
            }
        }
    }

    /**
     * Whether [fragment] may reach the reassembler. In DTLS 1.2 every handshake message but Finished travels in clear text,
     * and Finished never does. Once only Finished is missing, clear text cannot add to the handshake any more. After the
     * handshake no message is taken at all: one the peer has sent before means that it lost our last flight, anything else
     * is dropped (there is no renegotiation). A message only our own side sends in this handshake is not the peer's: it is left over from
     * one in which the roles were the other way round, or an echo. A HelloVerifyRequest is not supported and must not use up its message number.
     */
    private fun isAdmissible(
        fragment: HandshakeFragment,
        origin: FragmentOrigin,
    ): Boolean {
        val finished = fragment.msgType == HandshakeType.Finished
        val rightEpoch = finished == (origin == FragmentOrigin.Authenticated)
        val fromPeer = fragment.msgType.canComeTo(role)
        return when (phase) {
            Dtls12Phase.AwaitServerHello -> rightEpoch && fromPeer && fragment.msgType != HandshakeType.HelloVerifyRequest
            is Dtls12Phase.AwaitServerCertificate,
            is Dtls12Phase.AwaitServerKeyExchange,
            is Dtls12Phase.AwaitCertificateRequest,
            is Dtls12Phase.AwaitServerHelloDone,
            Dtls12Phase.AwaitClientHello,
            is Dtls12Phase.AwaitClientCertificate,
            is Dtls12Phase.AwaitClientKeyExchange,
            is Dtls12Phase.AwaitCertificateVerify,
            -> rightEpoch && fromPeer
            is Dtls12Phase.AwaitFinished -> rightEpoch && finished
            is Dtls12Phase.Established -> {
                // In DTLS 1.2 the server sends the last flight, so only it may have to send it again. A finished
                // peer that answered too would be answered in turn, for ever where the round trip exceeds the limit on it.
                val repeated = rightEpoch && reassembler.isRetransmission(fragment)
                if (repeated && role == DtlsRole.Server) peerRetransmitAfterEstablished = true
                false
            }
            Dtls12Phase.NotStarted, is Dtls12Phase.Ended -> false
        }
    }

    private fun HandshakeType.canComeTo(role: DtlsRole): Boolean =
        when (this) {
            HandshakeType.ClientHello, HandshakeType.ClientKeyExchange, HandshakeType.CertificateVerify -> role == DtlsRole.Server
            HandshakeType.ServerHello,
            HandshakeType.ServerKeyExchange,
            HandshakeType.CertificateRequest,
            HandshakeType.ServerHelloDone,
            -> role == DtlsRole.Client
            else -> true
        }

    /** The one place that says which message each phase takes. Everything else ends the handshake. */
    private fun handle(
        message: HandshakeMessage,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val type = message.msgType
        when (val current = phase) {
            Dtls12Phase.AwaitServerHello -> if (type == HandshakeType.ServerHello) onServerHello(message) else unexpected()
            is Dtls12Phase.AwaitServerCertificate ->
                if (type == HandshakeType.Certificate) {
                    onCertificate(message) { phase = Dtls12Phase.AwaitServerKeyExchange(current.hellos, it) }
                } else {
                    unexpected()
                }
            is Dtls12Phase.AwaitServerKeyExchange ->
                if (type == HandshakeType.ServerKeyExchange) onServerKeyExchange(current, message) else unexpected()
            is Dtls12Phase.AwaitCertificateRequest ->
                if (type == HandshakeType.CertificateRequest) {
                    transcript.append(message)
                    phase = Dtls12Phase.AwaitServerHelloDone(current.hellos, current.certificate, current.premaster)
                } else {
                    unexpected()
                }
            is Dtls12Phase.AwaitServerHelloDone ->
                if (type == HandshakeType.ServerHelloDone) {
                    transcript.append(message)
                    sendClientFinishFlight(current, out, now)
                } else {
                    unexpected()
                }
            Dtls12Phase.AwaitClientHello -> if (type == HandshakeType.ClientHello) onClientHello(message, out, now) else unexpected()
            is Dtls12Phase.AwaitClientCertificate ->
                if (type == HandshakeType.Certificate) {
                    onCertificate(message) { phase = Dtls12Phase.AwaitClientKeyExchange(current.hellos, it) }
                } else {
                    unexpected()
                }
            is Dtls12Phase.AwaitClientKeyExchange ->
                if (type == HandshakeType.ClientKeyExchange) onClientKeyExchange(current, message) else unexpected()
            is Dtls12Phase.AwaitCertificateVerify ->
                if (type == HandshakeType.CertificateVerify) onCertificateVerify(current, message) else unexpected()
            is Dtls12Phase.AwaitFinished -> if (type == HandshakeType.Finished) onFinished(current, message, out, now) else unexpected()
            Dtls12Phase.NotStarted, is Dtls12Phase.Established, is Dtls12Phase.Ended -> Unit
        }
    }

    private fun unexpected() = fail(DtlsFailureReason.HandshakeFailure)

    // ── both roles ───────────────────────────────────────────────────────────────────────────────

    private inline fun onCertificate(
        message: HandshakeMessage,
        advance: (ReceivedCertificate) -> Unit,
    ) {
        val list = CertificateMessage.parse(message.body) ?: return unexpected()
        val received =
            try {
                val der = list.certificates.firstOrNull() ?: return fail(DtlsFailureReason.PeerCertificateMissing)
                ReceivedCertificate.of(der, factory)
            } finally {
                list.releaseViews()
            }
        when (received) {
            is Check.Passed -> {
                transcript.append(message)
                advance(received.value)
            }
            Check.Refused -> unexpected()
        }
    }

    private fun onFinished(
        current: Dtls12Phase.AwaitFinished,
        message: HandshakeMessage,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val peerLabel =
            when (role) {
                DtlsRole.Client -> Tls12KeySchedule.SERVER_FINISHED_LABEL
                DtlsRole.Server -> Tls12KeySchedule.CLIENT_FINISHED_LABEL
            }
        val expected = withTranscriptHash { keySchedule.verifyData(current.keys.master, peerLabel, it) }
        val confirmed =
            try {
                AuthenticatedPeer.confirm(current.certificate, expected, message.body)
            } finally {
                expected.freeIfNeeded()
            }
        when (confirmed) {
            is Check.Passed -> {
                transcript.append(message)
                if (role == DtlsRole.Server) sendServerFinishFlight(current.keys, out, now)
                establish(confirmed.value, current.keys)
            }
            Check.Refused -> unexpected()
        }
    }

    // ── client role ──────────────────────────────────────────────────────────────────────────────

    private fun onServerHello(message: HandshakeMessage) {
        val sh = ServerHello.parse(message.body) ?: return unexpected()
        // Every field is a view over `message.body`; what survives this handler is copied.
        try {
            if (sh.cipherSuite != CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256) return unexpected()
            phase = Dtls12Phase.AwaitServerCertificate(Hellos(copyOf(sh.random), masterSecretKind(sh.extensions)))
        } finally {
            sh.releaseViews()
        }
        transcript.append(message)
    }

    private fun masterSecretKind(peerExtensions: List<Extension>): MasterSecretKind =
        if (peerExtensions.any { it.type == ExtensionType.ExtendedMasterSecret }) MasterSecretKind.Extended else MasterSecretKind.Classic

    /** The signature over the key exchange is what proves the server's certificate in DTLS 1.2 (RFC 8422 §5.4). */
    private fun onServerKeyExchange(
        current: Dtls12Phase.AwaitServerKeyExchange,
        message: HandshakeMessage,
    ) {
        val ske = ServerKeyExchange.parse(message.body) ?: return unexpected()
        try {
            if (ske.curve != NamedGroup.Secp256r1) return unexpected()
            val signed = signedParamsBytes(ske, current.hellos.peerRandom)
            val proven =
                try {
                    ProvenCertificate.verify(current.certificate, signed, ske.signatureScheme, ske.signature, factory)
                } finally {
                    signed.freeIfNeeded()
                }
            if (proven !is Check.Passed) return unexpected()
            when (val premaster = ecdhe.agree(ske.publicPoint)) {
                is Check.Passed ->
                    phase = Dtls12Phase.AwaitCertificateRequest(current.hellos, proven.value, premaster.value)
                Check.Refused -> return unexpected()
            }
        } finally {
            ske.releaseViews()
        }
        transcript.append(message)
    }

    private fun sendClientFinishFlight(
        current: Dtls12Phase.AwaitServerHelloDone,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val flight = mutableListOf<FlightItem>()
        // Certificate (our own — WebRTC mutual auth), then ClientKeyExchange.
        val certMsg = buildBody { CertificateMessage(listOf(certificate.derEncoded)).bodyInto(it) }
        flight += plain(HandshakeType.Certificate, certMsg)
        val cke = buildBody { ClientKeyExchange(ecdhe.localPublicPoint).bodyInto(it) }
        flight += plain(HandshakeType.ClientKeyExchange, cke)
        // Derive keys now that both points are known — session_hash (RFC 7627) is the transcript through
        // ClientKeyExchange, so this MUST run before CertificateVerify is appended.
        val keys = deriveKeys(current.hellos, current.premaster)
        // CertificateVerify proves we own the cert whose fingerprint is in our SDP — sign the transcript
        // so far (ClientHello … ClientKeyExchange) with our identity key.
        flight += buildCertificateVerify()
        // ChangeCipherSpec then the encrypted Finished.
        flight += FlightItem.Plain(ContentType.ChangeCipherSpec, singleByte(1))
        flight += buildFinished(Tls12KeySchedule.CLIENT_FINISHED_LABEL, keys)
        phase = Dtls12Phase.AwaitFinished(keys, current.certificate)
        reassembler.discardUnauthenticated()
        emitFlight(flight, out, now)
    }

    private fun buildCertificateVerify(): FlightItem {
        val message = transcript.currentBytes()
        val raw = blockingSignatures().ops.signBlocking(certificate.signingKey, message)
        val derSig = if (ecdsaSignatureEncoding == EcdsaSignatureEncoding.Der) raw else ecdsaSignatureToDer(SignatureScheme.EcdsaP256, raw)
        val body = buildBody { CertificateVerify(SignatureSchemeId.EcdsaSecp256r1Sha256, derSig).bodyInto(it) }
        // All three are scratch for this one signature, and `derSig === raw` on a platform whose native
        // encoding is already DER — freeing it twice would be a double release, hence the identity check.
        message.freeIfNeeded()
        if (derSig !== raw) raw.freeIfNeeded()
        derSig.freeIfNeeded()
        return plain(HandshakeType.CertificateVerify, body)
    }

    // ── server role ──────────────────────────────────────────────────────────────────────────────

    private fun onClientHello(
        message: HandshakeMessage,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val ch = ClientHello.parse(message.body) ?: return unexpected()
        try {
            if (CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256 !in ch.cipherSuites) return unexpected()
            val hellos = Hellos(copyOf(ch.random), masterSecretKind(ch.extensions))
            transcript.append(message)
            sendServerHelloFlight(ch, hellos, out, now)
            phase = Dtls12Phase.AwaitClientCertificate(hellos)
        } finally {
            ch.releaseViews()
        }
    }

    private fun onClientKeyExchange(
        current: Dtls12Phase.AwaitClientKeyExchange,
        message: HandshakeMessage,
    ) {
        val cke = ClientKeyExchange.parse(message.body) ?: return unexpected()
        val premaster =
            try {
                ecdhe.agree(cke.publicPoint)
            } finally {
                cke.releaseViews()
            }
        when (premaster) {
            is Check.Passed -> {
                transcript.append(message)
                phase = Dtls12Phase.AwaitCertificateVerify(deriveKeys(current.hellos, premaster.value), current.certificate)
            }
            Check.Refused -> unexpected()
        }
    }

    /** The client's proof that it owns its certificate: a signature over the handshake up to here (RFC 5246 §7.4.8). */
    private fun onCertificateVerify(
        current: Dtls12Phase.AwaitCertificateVerify,
        message: HandshakeMessage,
    ) {
        val cv = CertificateVerify.parse(message.body) ?: return unexpected()
        val signed = transcript.currentBytes()
        val proven =
            try {
                ProvenCertificate.verify(current.certificate, signed, cv.signatureScheme, cv.signature, factory)
            } finally {
                signed.freeIfNeeded()
                cv.releaseViews()
            }
        when (proven) {
            is Check.Passed -> {
                transcript.append(message)
                phase = Dtls12Phase.AwaitFinished(current.keys, proven.value)
                reassembler.discardUnauthenticated()
            }
            Check.Refused -> unexpected()
        }
    }

    private fun sendServerHelloFlight(
        ch: ClientHello,
        hellos: Hellos,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val flight = mutableListOf<FlightItem>()
        val extensions = mutableListOf<Extension>()
        if (hellos.masterSecret == MasterSecretKind.Extended) extensions += Extension(ExtensionType.ExtendedMasterSecret, empty())
        // Echo an empty renegotiation_info when the client indicated RFC 5746 support (initial handshake:
        // renegotiated_connection is zero-length). Required by OpenSSL; browsers/BoringSSL send it too.
        val securesRenegotiation =
            ch.extensions.any { it.type == ExtensionType.RenegotiationInfo } || ch.cipherSuites.any { it.value == RENEGOTIATION_SCSV }
        if (securesRenegotiation) extensions += renegotiationInfoExtension()
        // Echo the selected DTLS-SRTP profile (RFC 5764 §4.1.2) when the client offered use_srtp — required
        // by pion/dtls, which fatally alerts a server that omits it. Server response = one selected profile.
        selectSrtpProfile(ch)?.let { extensions += useSrtpServerExtension(it) }
        val legacySessionId = empty()
        val sh =
            buildBody {
                ServerHello(
                    ProtocolVersion.Dtls12,
                    localRandom,
                    legacySessionId,
                    CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256,
                    extensions,
                ).bodyInto(it)
            }
        legacySessionId.freeIfNeeded()
        for (extension in extensions) extension.body.freeIfNeeded()
        flight += plain(HandshakeType.ServerHello, sh)

        val certMsg = buildBody { CertificateMessage(listOf(certificate.derEncoded)).bodyInto(it) }
        flight += plain(HandshakeType.Certificate, certMsg)

        val skeMessage = serverKeyExchange(hellos)
        val ske = buildBody { skeMessage.bodyInto(it) }
        // `serverKeyExchange` builds both of these itself (a copy of our point, a fresh signature) and
        // `bodyInto` copies them into `ske` — so despite the name, this is the *built* case of
        // [ServerKeyExchange.releaseViews], not the decoded one, and the buffers really are ours.
        skeMessage.releaseViews()
        flight += plain(HandshakeType.ServerKeyExchange, ske)

        // CertificateRequest — WebRTC mutual auth (RFC 8827): ask the client for its certificate.
        flight += plain(HandshakeType.CertificateRequest, certificateRequestBody())

        flight += plain(HandshakeType.ServerHelloDone, empty())
        emitFlight(flight, out, now)
    }

    private fun sendServerFinishFlight(
        keys: SessionKeys,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val flight = mutableListOf<FlightItem>()
        flight += FlightItem.Plain(ContentType.ChangeCipherSpec, singleByte(1))
        flight += buildFinished(Tls12KeySchedule.SERVER_FINISHED_LABEL, keys)
        emitFlight(flight, out, now)
    }

    private fun serverKeyExchange(hellos: Hellos): ServerKeyExchange {
        val point = copyOf(ecdhe.localPublicPoint)
        // `unsigned` exists only so `signServerParams` can serialize the params it signs over; its
        // placeholder signature is a real buffer and its `point` is shared with the result below, so only
        // the placeholder is released here.
        val placeholder = empty()
        val unsigned = ServerKeyExchange(NamedGroup.Secp256r1, point, SignatureSchemeId.EcdsaSecp256r1Sha256, placeholder)
        val signed = signServerParams(unsigned, hellos)
        placeholder.freeIfNeeded()
        return ServerKeyExchange(NamedGroup.Secp256r1, point, SignatureSchemeId.EcdsaSecp256r1Sha256, signed)
    }

    // ── key schedule + Finished ──────────────────────────────────────────────────────────────────

    /** Consumes [premaster]; the transcript has to end with the ClientKeyExchange, which the session hash covers. */
    private fun deriveKeys(
        hellos: Hellos,
        premaster: PlatformBuffer,
    ): SessionKeys {
        val clientRandom = clientRandom(hellos)
        val serverRandom = serverRandom(hellos)
        val sessionHash =
            when (hellos.masterSecret) {
                MasterSecretKind.Extended -> transcript.currentSha256()
                MasterSecretKind.Classic -> null
            }
        val master =
            try {
                keySchedule.masterSecret(premaster, clientRandom, serverRandom, sessionHash)
            } finally {
                premaster.freeNativeMemory()
                // The session hash is a one-shot input to the extended-master-secret PRF (RFC 7627).
                sessionHash?.freeIfNeeded()
            }
        val keyBlock = keySchedule.keyBlock(master, serverRandom, clientRandom, Dtls12RecordProtection.KEY_BLOCK_BYTES)
        // `fromKeyBlock` copies out of the block, so it is spent as soon as it has been split.
        val protection = Dtls12RecordProtection.fromKeyBlock(keyBlock, client = role == DtlsRole.Client, factory)
        keyBlock.freeIfNeeded()
        return SessionKeys(hellos, master, protection)
    }

    private fun buildFinished(
        label: String,
        keys: SessionKeys,
    ): FlightItem =
        withTranscriptHash { hash ->
            FlightItem.Protected(framed(HandshakeType.Finished, keySchedule.verifyData(keys.master, label, hash)), keys.protection)
        }

    /**
     * Run [block] with the transcript hash at this instant, releasing it afterwards. Every use of the
     * running hash is a one-shot input to a signature, a MAC or a key derivation — none of them retain it.
     */
    private inline fun <T> withTranscriptHash(block: (ReadBuffer) -> T): T {
        val hash = transcript.currentSha256()
        return try {
            block(hash)
        } finally {
            hash.freeIfNeeded()
        }
    }

    // ── ECDSA sign / verify over the ServerKeyExchange params ─────────────────────────────────────

    private fun signServerParams(
        ske: ServerKeyExchange,
        hellos: Hellos,
    ): ReadBuffer {
        val message = signedParamsBytes(ske, hellos.peerRandom)
        val raw = blockingSignatures().ops.signBlocking(certificate.signingKey, message)
        message.freeIfNeeded() // serialized for this one signature and nothing else
        val der = if (ecdsaSignatureEncoding == EcdsaSignatureEncoding.Der) raw else ecdsaSignatureToDer(SignatureScheme.EcdsaP256, raw)
        if (der !== raw) raw.freeIfNeeded() // identical on a platform whose native encoding is already DER
        return der
    }

    /** CertificateRequest body: `ecdsa_sign` type, `ecdsa_secp256r1_sha256` sig-alg, no CA hints. */
    private fun certificateRequestBody(): ReadBuffer =
        buildBody {
            it.writeByte(1) // certificate_types length
            it.writeByte(64) // ecdsa_sign
            it.writeShort(2) // supported_signature_algorithms length
            it.writeShort(SignatureSchemeId.EcdsaSecp256r1Sha256.value.toShort())
            it.writeShort(0) // certificate_authorities length (empty)
        }

    /** `client_random ‖ server_random ‖ ServerECDHParams` — the bytes the ServerKeyExchange signs (RFC 8422 §5.4). */
    private fun signedParamsBytes(
        ske: ServerKeyExchange,
        peerRandom: ReadBuffer,
    ): ReadBuffer {
        val params = buildBody { ske.serverEcdhParamsInto(it) }
        val out = factory.allocate((RANDOM_BYTES * 2 + params.remaining()).bytes, ByteOrder.BIG_ENDIAN)
        writeView(out, if (role == DtlsRole.Client) localRandom else peerRandom)
        writeView(out, if (role == DtlsRole.Server) localRandom else peerRandom)
        writeView(out, params)
        out.resetForRead()
        params.freeIfNeeded() // copied into `out`
        return out
    }

    // ── flight assembly + record emission ────────────────────────────────────────────────────────

    private fun beginClientHelloFlight(
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val extensions =
            listOf(
                supportedGroupsExtension(),
                ecPointFormatsExtension(),
                signatureAlgorithmsExtension(),
                Extension(ExtensionType.ExtendedMasterSecret, empty()),
                // RFC 5746: advertise secure-renegotiation support so servers that require it (OpenSSL)
                // accept our initial handshake. Empty renegotiated_connection = initial handshake.
                renegotiationInfoExtension(),
                // RFC 5764: offer use_srtp — every WebRTC peer negotiates DTLS-SRTP, and a strict server
                // expects it. Our server (below) echoes the selected profile back.
                useSrtpClientExtension(),
            )
        val legacySessionId = empty()
        val legacyCookie = empty() // no cookie on the initial hello
        val ch =
            buildBody {
                ClientHello(
                    ProtocolVersion.Dtls12,
                    localRandom,
                    legacySessionId,
                    legacyCookie,
                    listOf(CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256),
                    extensions,
                ).bodyInto(it)
            }
        // Every part of the hello is copied into `ch` by `bodyInto`, so this is their last reader.
        // `localRandom` is NOT here: it is retained for the key schedule and freed in [close].
        legacySessionId.freeIfNeeded()
        legacyCookie.freeIfNeeded()
        for (extension in extensions) extension.body.freeIfNeeded()
        val item = plain(HandshakeType.ClientHello, ch)
        emitFlight(listOf(item), out, now)
    }

    /** Frame [body] as one handshake message, hash it into the transcript, and return its wire form. **Consumes [body].** */
    private fun framed(
        msgType: HandshakeType,
        body: ReadBuffer,
    ): ReadBuffer {
        val message = HandshakeMessage(msgType, sendMsgSeq++, body)
        transcript.append(message)
        val wire = factory.allocate(message.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        message.encodeInto(wire)
        wire.resetForRead()
        body.freeIfNeeded()
        return wire
    }

    private fun plain(
        msgType: HandshakeType,
        body: ReadBuffer,
    ): FlightItem = FlightItem.Plain(ContentType.Handshake, framed(msgType, body))

    private fun emitFlight(
        flight: List<FlightItem>,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        for (item in flight) out += emit(item)
        // Superseded: the previous flight is never retransmitted again and this field was its only
        // reference (see the DTLS 1.3 twin).
        lastFlight?.forEach { it.payload.freeIfNeeded() }
        lastFlight = flight
        timer.sent(now)
    }

    private fun emit(item: FlightItem): ReadBuffer =
        when (item) {
            is FlightItem.Plain -> encode(DtlsRecord(item.contentType, ProtocolVersion.Dtls12, EPOCH_0, epoch0Seq++, item.payload))
            is FlightItem.Protected -> {
                val seq = epoch1Seq++
                val sealed = item.protection.seal(item.payload, EPOCH_1, seq, ContentType.Handshake.value, DTLS12)
                try {
                    encode(DtlsRecord(ContentType.Handshake, ProtocolVersion.Dtls12, EPOCH_1, seq, sealed))
                } finally {
                    sealed.freeIfNeeded()
                }
            }
        }

    // ── protected records ────────────────────────────────────────────────────────────────────────

    private fun protection(): Dtls12RecordProtection? =
        when (val p = phase) {
            is Dtls12Phase.AwaitCertificateVerify -> p.keys.protection
            is Dtls12Phase.AwaitFinished -> p.keys.protection
            is Dtls12Phase.Established -> p.keys.protection
            Dtls12Phase.NotStarted,
            Dtls12Phase.AwaitServerHello,
            is Dtls12Phase.AwaitServerCertificate,
            is Dtls12Phase.AwaitServerKeyExchange,
            is Dtls12Phase.AwaitCertificateRequest,
            is Dtls12Phase.AwaitServerHelloDone,
            Dtls12Phase.AwaitClientHello,
            is Dtls12Phase.AwaitClientCertificate,
            is Dtls12Phase.AwaitClientKeyExchange,
            is Dtls12Phase.Ended,
            -> null
        }

    private fun Dtls12RecordProtection.open(
        record: DtlsRecord,
        type: ContentType,
    ): ReadBuffer? = open(record.fragment, record.epoch, record.sequenceNumber, type.value, DTLS12)

    /** Nothing is opened as application data before the peer is authenticated. */
    private fun openApplicationData(record: DtlsRecord): ReadBuffer? {
        if (record.epoch != EPOCH_1) return null
        return (phase as? Dtls12Phase.Established)?.keys?.protection?.open(record, ContentType.ApplicationData)
    }

    /** Only an alert that decrypts under the current keys is the peer's; any other is dropped (RFC 6347 section 4.1.2.7). */
    private fun onAlert(record: DtlsRecord) {
        if (record.epoch != EPOCH_1) return
        val content = protection()?.open(record, ContentType.Alert) ?: return
        try {
            when (TlsAlert.parse(content, ProtocolVersion.Dtls12)) {
                TlsAlert.CloseNotify -> end(DtlsState.Closed)
                TlsAlert.Fatal -> fail(DtlsFailureReason.HandshakeFailure)
                TlsAlert.Ignorable -> Unit
            }
        } finally {
            content.freeIfNeeded()
        }
    }

    // ── terminal transitions ─────────────────────────────────────────────────────────────────────

    private fun establish(
        peer: AuthenticatedPeer,
        keys: SessionKeys,
    ) {
        timer.stop()
        phase = Dtls12Phase.Established(peer, keys, DtlsState.Established(peer.fingerprint, DtlsVersion.Dtls12))
    }

    private fun fail(reason: DtlsFailureReason) = end(DtlsState.Failed(reason))

    /** Terminal: the keys go now, so nothing after this can use them. */
    private fun end(state: DtlsState) {
        timer.stop()
        held.close()
        phase.release()
        phase = Dtls12Phase.Ended(state)
    }

    private fun isHandshaking(): Boolean = phase !is Dtls12Phase.Established && phase !is Dtls12Phase.Ended

    private fun stateNow(): DtlsState =
        when (val p = phase) {
            is Dtls12Phase.Established -> p.state
            is Dtls12Phase.Ended -> p.state
            else -> DtlsState.Handshaking
        }

    private fun step(
        records: List<ReadBuffer>,
        appData: List<ReadBuffer>,
    ): DtlsStep = DtlsStep(records, appData, stateNow())

    // ── extension builders ───────────────────────────────────────────────────────────────────────

    private fun supportedGroupsExtension(): Extension {
        val body = factory.allocate(4.bytes, ByteOrder.BIG_ENDIAN)
        body.writeShort(2) // list length
        body.writeShort(NamedGroup.Secp256r1.value.toShort())
        body.resetForRead()
        return Extension(ExtensionType.SupportedGroups, body)
    }

    private fun ecPointFormatsExtension(): Extension {
        val body = factory.allocate(2.bytes, ByteOrder.BIG_ENDIAN)
        body.writeByte(1) // list length
        body.writeByte(0) // uncompressed
        body.resetForRead()
        return Extension(ExtensionType.EcPointFormats, body)
    }

    private fun signatureAlgorithmsExtension(): Extension {
        val body = factory.allocate(4.bytes, ByteOrder.BIG_ENDIAN)
        body.writeShort(2) // list length
        body.writeShort(SignatureSchemeId.EcdsaSecp256r1Sha256.value.toShort())
        body.resetForRead()
        return Extension(ExtensionType.SignatureAlgorithms, body)
    }

    /** RFC 5746 renegotiation_info for an initial handshake: a single zero byte (empty renegotiated_connection). */
    private fun renegotiationInfoExtension(): Extension {
        val body = factory.allocate(1.bytes, ByteOrder.BIG_ENDIAN)
        body.writeByte(0) // renegotiated_connection length = 0
        body.resetForRead()
        return Extension(ExtensionType.RenegotiationInfo, body)
    }

    /** ClientHello `use_srtp` (RFC 5764 §4.1.2): our supported profiles, most-preferred first, empty MKI. */
    private fun useSrtpClientExtension(): Extension {
        val body = factory.allocate((2 + SUPPORTED_SRTP_PROFILES.size * 2 + 1).bytes, ByteOrder.BIG_ENDIAN)
        body.writeShort((SUPPORTED_SRTP_PROFILES.size * 2).toShort()) // SRTPProtectionProfiles length
        for (p in SUPPORTED_SRTP_PROFILES) body.writeShort(p.toShort())
        body.writeByte(0) // srtp_mki<0..255> = empty
        body.resetForRead()
        return Extension(ExtensionType.UseSrtp, body)
    }

    /** ServerHello `use_srtp` (RFC 5764 §4.1.2): the single selected [profile], empty MKI. */
    private fun useSrtpServerExtension(profile: SrtpProtectionProfile): Extension {
        val body = factory.allocate((2 + 2 + 1).bytes, ByteOrder.BIG_ENDIAN)
        body.writeShort(2) // one SRTPProtectionProfile (2 bytes)
        body.writeShort(profile.value.toShort())
        body.writeByte(0) // srtp_mki<0..255> = empty
        body.resetForRead()
        return Extension(ExtensionType.UseSrtp, body)
    }

    /**
     * The first client-offered SRTP profile we support (RFC 5764 §4.1.2 `use_srtp`), or null if the client
     * sent no `use_srtp` extension. Malformed bodies yield null (a lenient no-negotiation, never a throw).
     */
    private fun selectSrtpProfile(ch: ClientHello): SrtpProtectionProfile? {
        val body = ch.extensions.firstOrNull { it.type.value == ExtensionType.UseSrtp.value }?.body ?: return null
        val n = body.remaining()
        if (n < 2) return null
        val profilesLen = body.u16(0)
        if (profilesLen % 2 != 0 || 2 + profilesLen > n) return null
        var off = 2
        while (off + 2 <= 2 + profilesLen) {
            val id = body.u16(off)
            if (id in SUPPORTED_SRTP_PROFILES) return SrtpProtectionProfile(id)
            off += 2
        }
        return null
    }

    // ── small buffer helpers ─────────────────────────────────────────────────────────────────────

    private inline fun buildBody(block: (WriteBuffer) -> Unit): ReadBuffer {
        val b = factory.allocate(MAX_MESSAGE_BYTES.bytes, ByteOrder.BIG_ENDIAN)
        block(b)
        b.resetForRead()
        return b
    }

    private fun randomBytes(n: Int): ReadBuffer {
        val b = factory.allocate(n.bytes, ByteOrder.BIG_ENDIAN)
        var i = 0
        while (i < n) {
            val r = random.nextInt()
            var shift = 24
            while (i < n && shift >= 0) {
                b.writeByte(((r ushr shift) and 0xFF).toByte())
                i++
                shift -= 8
            }
        }
        b.resetForRead()
        return b
    }

    /**
     * A copy of [random] (32 bytes) with the RFC 8446 §4.1.3 downgrade sentinel `44 4F 57 4E 47 52 44 01`
     * ("DOWNGRD\x01") written over its last 8 bytes — the signal a 1.3-capable server sends when it
     * negotiates DTLS 1.2. The high 24 bytes stay random. Read-ready.
     */
    private fun stampDowngradeSentinel(random: ReadBuffer): ReadBuffer {
        val b = factory.allocate(RANDOM_BYTES.bytes, ByteOrder.BIG_ENDIAN)
        val p = random.position()
        for (i in 0 until RANDOM_BYTES - DOWNGRADE_SENTINEL.size) b.writeByte(random.get(p + i))
        for (v in DOWNGRADE_SENTINEL) b.writeByte(v.toByte())
        random.position(p)
        b.resetForRead()
        return b
    }

    private fun singleByte(v: Int): ReadBuffer {
        val b = factory.allocate(1.bytes, ByteOrder.BIG_ENDIAN)
        b.writeByte(v.toByte())
        b.resetForRead()
        return b
    }

    private fun empty(): ReadBuffer {
        val b = factory.allocate(1.bytes, ByteOrder.BIG_ENDIAN)
        b.resetForRead()
        b.setLimit(0)
        return b
    }

    private fun copyOf(src: ReadBuffer): ReadBuffer {
        val p = src.position()
        val out = factory.allocate(maxOf(src.remaining(), 1).bytes, ByteOrder.BIG_ENDIAN)
        out.write(src)
        src.position(p)
        out.resetForRead()
        return out
    }

    private fun encode(record: DtlsRecord): ReadBuffer {
        val b = factory.allocate(record.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        record.encodeInto(b)
        b.resetForRead()
        return b
    }

    private fun writeView(
        dest: WriteBuffer,
        view: ReadBuffer,
    ) {
        val p = view.position()
        dest.write(view)
        view.position(p)
    }

    private companion object {
        const val RANDOM_BYTES = 32
        const val EPOCH_0 = 0
        const val EPOCH_1 = 1
        const val DTLS12 = 0xFEFD
        const val RENEGOTIATION_SCSV = 0x00FF // TLS_EMPTY_RENEGOTIATION_INFO_SCSV (RFC 5746 §3.3)
        const val MAX_MESSAGE_BYTES = 4096

        // "DOWNGRD\x01" — the RFC 8446 §4.1.3 sentinel a 1.3-capable server stamps into its ServerHello
        // Random when negotiating DTLS 1.2 (List, not a primitive array — directive #1).
        val DOWNGRADE_SENTINEL: List<Int> = listOf(0x44, 0x4F, 0x57, 0x4E, 0x47, 0x52, 0x44, 0x01)

        // DTLS-SRTP profiles we negotiate (RFC 5764), most-preferred first — mirrors the BoringSSL oracle's
        // "SRTP_AEAD_AES_128_GCM:SRTP_AES128_CM_SHA1_80". We negotiate the extension for interop; SRTP key
        // export is Phase-2 media.
        val SUPPORTED_SRTP_PROFILES =
            listOf(
                SrtpProtectionProfile.AeadAes128Gcm.value,
                SrtpProtectionProfile.Aes128CmHmacSha1_80.value,
            )
    }
}

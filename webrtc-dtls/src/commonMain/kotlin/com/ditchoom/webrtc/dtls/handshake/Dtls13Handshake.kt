@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.EcdsaSignatureEncoding
import com.ditchoom.buffer.crypto.KeyAgreementCurve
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
import com.ditchoom.webrtc.dtls.KeyExchangeGroup
import com.ditchoom.webrtc.dtls.crypto.Dtls13RecordProtection
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.crypto.Tls13KeySchedule
import com.ditchoom.webrtc.dtls.wire.CertificateVerify
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ClientHello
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
import com.ditchoom.webrtc.dtls.wire.SignatureSchemeId
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.TlsAlert
import com.ditchoom.webrtc.dtls.wire.sliceOf
import com.ditchoom.webrtc.dtls.wire.u16
import com.ditchoom.webrtc.dtls.wire.u8
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The sans-io DTLS 1.3 handshake state machine for `TLS_AES_128_GCM_SHA256` (RFC 9147 over RFC 8446) —
 * the pure-Kotlin core the [com.ditchoom.webrtc.dtls.DtlsEngine] drives when 1.3 is negotiated. Caller
 * clocked (`now`), no coroutine, no wall clock. Byte-matched against the BoringSSL oracle.
 *
 * The (EC)DHE group is negotiable: a client advertises **every** supported group — X25519 (default,
 * browser-matching) and P-256 — in `supported_groups`, but key-shares only its preferred group. A server
 * that accepts that group completes in one round trip (the common case); a server that prefers a different
 * (but offered) group answers with a single HelloRetryRequest, and the client retries with a fresh
 * `key_share` (RFC 8446 §4.1.4). A server adopts whichever supported group the peer ends up key-sharing.
 * (ECDSA-P256 identity/signatures are unchanged; only the ephemeral key exchange varies.)
 *
 * WebRTC is **mutually authenticated** (RFC 8827), so both peers send Certificate + CertificateVerify.
 * The flights (the optional HelloRetryRequest exchange, if any, precedes the ServerHello):
 * ```
 *   client → ClientHello                                                        (epoch 0, plaintext)
 *  [server → HelloRetryRequest ; client → ClientHello (retry)                   (epoch 0, plaintext)]
 *   server → ServerHello                                                        (epoch 0, plaintext)
 *            {EncryptedExtensions, CertificateRequest, Certificate,
 *             CertificateVerify, Finished}                                      (epoch 2, handshake keys)
 *   client → {Certificate, CertificateVerify, Finished}                         (epoch 2, handshake keys)
 * ```
 * `{}` = protected under the DTLS 1.3 unified-header record layer ([Dtls13RecordProtection]). Application
 * data flows at epoch 3 (application traffic keys). There is no ChangeCipherSpec in DTLS 1.3; inbound ACK
 * records (RFC 9147 §7) are decrypted and ignored — the lossless caller-clocked path never needs them.
 */
internal class Dtls13Handshake(
    private val config: DtlsConfig,
    private val role: DtlsRole,
    private val certificate: SelfSignedCertificate,
) : DtlsHandshakeFsm {
    private val factory: BufferFactory = config.bufferFactory
    private val random = config.random
    private val schedule = Tls13KeySchedule(factory)
    private val reassembler = HandshakeReassembler(factory)
    private val transcript = TranscriptHash(factory, dtls13 = true)

    /** Protected records that overtook the ServerHello. */
    private val held = HeldRecords(factory)

    // The groups this RUNTIME can actually do, in our preference order. Curve support is a runtime
    // property rather than a platform one — see [EcdheKeyExchange.isAvailable] for the Android case that
    // made that concrete — so every decision below (what we advertise, what we key-share, what we accept,
    // what we ask a peer to retry with) is taken over this list and never over the full enum.
    private val availableGroups: List<KeyExchangeGroup> =
        KeyExchangeGroup.entries.filter { EcdheKeyExchange.isAvailable(it.agreementCurve) }

    // Our effective preference: the configured group when this runtime can do it, else the best one it
    // can. `config.keyExchangeGroup` stays the *request*; this is what we can honour. Empty means no
    // group at all, which every use site below turns into a typed BackendUnavailable rather than a throw.
    private val preferredGroup: KeyExchangeGroup? =
        config.keyExchangeGroup.takeIf { it in availableGroups } ?: availableGroups.firstOrNull()

    private var phase: Dtls13Phase = Dtls13Phase.NotStarted
    private val localRandom: ReadBuffer = randomBytes(RANDOM_BYTES)

    // Record send state: monotonic per epoch. Epoch 0 = plaintext, 2 = handshake keys, 3 = app keys.
    private var epoch0Seq = 0L
    private var epoch2Seq = 0L
    private var epoch3Seq = 0L

    private var sendMsgSeq = 0
    private var closed = false

    // Retransmission (RFC 9147 §5.8): the last flight + a backoff timer.
    private var lastFlight: List<FlightItem>? = null
    private val timer = RetransmitTimer()

    // Set within one onDatagram when, AFTER we reached Established, a handshake record arrives that the peer
    // has sent before — meaning the peer is still handshaking and retransmitting its flight, i.e. our final flight
    // was lost. RFC 6347 §4.2.4 / RFC 9147 §5.8.1: we must retain our last flight and retransmit it in
    // response, or a single lost final flight deadlocks (we sit Established, the peer retransmits forever
    // and times out). onDatagram re-emits lastFlight when this is set.
    private var peerRetransmitAfterEstablished = false

    // The clock instant of our most recent post-Established last-flight retransmit. We rate-limit that
    // response (below) to at most once per the timer's initial interval so two peers that BOTH finished cannot echo
    // each other's re-sent flights forever: if our final flight was truly lost the peer retransmits on its
    // own timer (spaced ≥ the timer's initial interval) and each retransmit still draws a response, but the peer's
    // immediate echo of OUR re-send (arriving within the interval — sub-RTT ≪ 1 s) is suppressed, so the
    // mutual handshake-record storm dies after one exchange instead of saturating the transport and
    // starving the SCTP handshake that rides above it (the impaired-lane stall the DTLS+SCTP repro caught).
    private var lastEstablishedResendAt: Instant? = null

    /** One message of a flight, kept for retransmission; [payload] is the flight's to free. */
    private sealed interface FlightItem {
        val payload: ReadBuffer

        class Plain(
            override val payload: ReadBuffer,
        ) : FlightItem

        class Protected(
            override val payload: ReadBuffer,
            val protection: Dtls13RecordProtection,
        ) : FlightItem
    }

    // ── sans-io surface ──────────────────────────────────────────────────────────────────────────

    override fun start(now: Instant): DtlsStep {
        check(phase == Dtls13Phase.NotStarted) { "start() called twice" }
        val out = mutableListOf<ReadBuffer>()
        when (role) {
            DtlsRole.Client ->
                // A runtime without any usable group is a typed terminal, not a throw.
                when (val offer = keyOffer(preferredGroup)) {
                    is Check.Passed -> sendClientHello(offer.value, RetryAllowance.OneLeft, Cookie.None, out, now)
                    Check.Refused -> fail(DtlsFailureReason.BackendUnavailable)
                }
            DtlsRole.Server -> phase = Dtls13Phase.AwaitClientHello
        }
        return step(out, emptyList())
    }

    private fun keyOffer(group: KeyExchangeGroup?): Check<KeyOffer> {
        val usable = group ?: return Check.Refused
        val ecdhe = EcdheKeyExchange.generateOrNull(usable.agreementCurve) ?: return Check.Refused
        return Check.Passed(KeyOffer(usable, ecdhe))
    }

    override fun onDatagram(
        datagram: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        if (phase is Dtls13Phase.Ended) return step(emptyList(), emptyList())
        val out = mutableListOf<ReadBuffer>()
        val appData = mutableListOf<ReadBuffer>()
        peerRetransmitAfterEstablished = false
        walkRecords(datagram, out, appData, now)
        if (phase !is Dtls13Phase.AwaitServerHello) held.release { walkRecords(it, out, appData, now) }
        // The peer retransmitted its handshake flight after we finished → our final flight was lost.
        // Retransmit it (RFC 6347 §4.2.4 / RFC 9147 §5.8.1) so the peer can complete, instead of sitting
        // Established while it retransmits into the void until its handshake budget expires. The handshake
        // keys outlive the handshake (see Dtls13Phase.Established), so re-emitting our epoch-2 flight is
        // sound; each retransmit gets fresh record sequence numbers via emit().
        if (peerRetransmitAfterEstablished && phase is Dtls13Phase.Established) {
            val last = lastEstablishedResendAt
            if (last == null || now - last >= timer.initial) {
                lastFlight?.let { flight ->
                    for (item in flight) out += emit(item)
                    lastEstablishedResendAt = now
                }
            }
        }
        // Keep our retransmit timer armed while we are still handshaking with an unacked flight. Every
        // reassembled message calls the timer, so receiving a PARTIAL peer flight (e.g. their
        // Certificate but not yet their Finished — the Finished was lost) leaves us with progress but NO
        // armed timer, and we stop retransmitting our own flight. Without this re-arm a lost final message
        // deadlocks both sides: we go silent, the peer waits. Reset the backoff to the initial interval —
        // receiving new handshake bytes is genuine progress, so retry promptly rather than at a grown delay.
        if (isHandshaking() && lastFlight != null && timer.deadline == null) {
            timer.restart(now)
        }
        return step(out, appData)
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
        val established = phase as? Dtls13Phase.Established ?: return step(emptyList(), emptyList())
        val record = established.application.protection.seal(applicationData, ContentType.ApplicationData.value, EPOCH_APP, epoch3Seq++)
        return step(listOf(record), emptyList())
    }

    override fun beginClose(now: Instant): DtlsStep {
        if (phase is Dtls13Phase.Ended) return DtlsStep(emptyList(), emptyList(), DtlsState.Closed)
        val out = mutableListOf<ReadBuffer>()
        (phase as? Dtls13Phase.Established)?.let { established ->
            val alert =
                buildBody {
                    it.writeByte(1) // warning
                    it.writeByte(0) // close_notify
                }
            out += established.application.protection.seal(alert, ContentType.Alert.value, EPOCH_APP, epoch3Seq++)
            // `seal` copies its content and does not consume it — the flight path re-seals the SAME payload on
            // every retransmit. This alert is never retransmitted, so its release is owed here.
            alert.freeIfNeeded()
        }
        end(DtlsState.Closed)
        return step(out, emptyList())
    }

    override fun nextDeadline(now: Instant): Instant? = if (isHandshaking()) timer.deadline else null

    /**
     * Release everything this FSM holds — key material, retained handshake artifacts, the transcript, the
     * reassembler's partial messages, and the last flight kept for retransmission. Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        phase.release()
        phase = Dtls13Phase.Ended(DtlsState.Closed)
        localRandom.freeIfNeeded()
        lastFlight?.forEach { it.payload.freeIfNeeded() }
        lastFlight = null
        transcript.close()
        reassembler.close()
        held.close()
        schedule.close()
    }

    // ── inbound record demux (mixed plaintext epoch-0 + unified-header epoch-2/3 in one datagram) ──

    private fun walkRecords(
        datagram: ReadBuffer,
        out: MutableList<ReadBuffer>,
        appData: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val start = datagram.position()
        val end = datagram.limit()
        var pos = start
        while (pos < end) {
            val firstByte = datagram.u8(pos)
            if (Dtls13RecordProtection.isUnifiedHeader(firstByte)) {
                if (!Dtls13RecordProtection.isSupportedHeader(firstByte)) return // a header form we cannot frame
                if (pos + Dtls13RecordProtection.HEADER_BYTES > end) return // truncated header — drop tail
                val len = datagram.u16(pos + 3)
                val recordEnd = pos + Dtls13RecordProtection.HEADER_BYTES + len
                if (recordEnd > end) return
                openProtected(datagram, pos, recordEnd, firstByte and 0x3, out, appData, now)
                pos = recordEnd
            } else {
                if (pos + DtlsRecord.HEADER_BYTES > end) return
                val bodyStart = pos + DtlsRecord.HEADER_BYTES
                val bodyEnd = bodyStart + datagram.u16(pos + DTLS_LENGTH_OFFSET)
                if (bodyEnd > end) return
                // The only clear text DTLS 1.3 has are the hellos. An alert or an ACK nobody authenticated is dropped.
                if (firstByte == ContentType.Handshake.value && datagram.u16(pos + DTLS_EPOCH_OFFSET) == EPOCH_0) {
                    // A slice of the received datagram — a REFERENCE on a pooled one, so it is released
                    // here rather than dropped. Every plaintext record in every ClientHello datagram.
                    val body = datagram.sliceOf(bodyStart, bodyEnd)
                    try {
                        processHandshakeBytes(body, FragmentOrigin.Unauthenticated, out, now)
                    } finally {
                        body.freeIfNeeded()
                    }
                }
                pos = bodyEnd
            }
            if (phase is Dtls13Phase.Ended) return
        }
    }

    private fun openProtected(
        datagram: ReadBuffer,
        start: Int,
        end: Int,
        epochBits: Int,
        out: MutableList<ReadBuffer>,
        appData: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        when (epochBits) {
            EPOCH_HANDSHAKE ->
                if (phase is Dtls13Phase.AwaitServerHello) {
                    held.hold(datagram, start, end)
                } else {
                    handshakeProtection()?.open(datagram, start, end)?.let { onHandshakeEpoch(it, out, now) }
                }
            EPOCH_APP -> applicationProtection()?.open(datagram, start, end)?.let { onApplicationEpoch(it, appData) }
            else -> Unit
        }
    }

    private fun handshakeProtection(): Dtls13RecordProtection? =
        when (val p = phase) {
            is Dtls13Phase.AwaitEncryptedExtensions -> p.keys.protection
            is Dtls13Phase.AwaitCertificateRequest -> p.keys.protection
            is Dtls13Phase.AuthenticatingServer -> p.keys.protection
            is Dtls13Phase.AuthenticatingClient -> p.keys.protection
            is Dtls13Phase.Established -> p.keys.protection
            Dtls13Phase.NotStarted,
            is Dtls13Phase.AwaitServerHello,
            Dtls13Phase.AwaitClientHello,
            is Dtls13Phase.AwaitRetriedClientHello,
            is Dtls13Phase.Ended,
            -> null
        }

    /** A server has the keys before the client is authenticated, but nothing is opened with them until it is. */
    private fun applicationProtection(): Dtls13RecordProtection? = (phase as? Dtls13Phase.Established)?.application?.protection

    // `opened.content` is the AEAD's own output buffer, narrowed in place — not a slice — so every branch owes it a
    // release except the one that hands it to the driver.

    private fun onHandshakeEpoch(
        opened: Dtls13RecordProtection.Opened,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        try {
            when (opened.contentType) {
                ContentType.Handshake.value -> processHandshakeBytes(opened.content, FragmentOrigin.Authenticated, out, now)
                ContentType.Alert.value -> if (isHandshaking()) onAlert(opened.content)
                else -> Unit // an ACK (RFC 9147 section 7), or a type that has no place in this epoch
            }
        } finally {
            opened.content.freeIfNeeded()
        }
    }

    private fun onApplicationEpoch(
        opened: Dtls13RecordProtection.Opened,
        appData: MutableList<ReadBuffer>,
    ) {
        when (opened.contentType) {
            ContentType.ApplicationData.value -> appData += opened.content // transferred to the driver
            ContentType.Alert.value ->
                try {
                    onAlert(opened.content)
                } finally {
                    opened.content.freeIfNeeded()
                }
            // An ACK, a NewSessionTicket, or a KeyUpdate. The sender of a KeyUpdate may not use its new keys before we
            // acknowledge it (RFC 9147 section 8), which we do not, so the session stays on this epoch.
            else -> opened.content.freeIfNeeded()
        }
    }

    /** An alert that decrypted under the current keys, so it is the peer's. */
    private fun onAlert(content: ReadBuffer) {
        when (TlsAlert.parse(content, ProtocolVersion.Dtls13)) {
            TlsAlert.CloseNotify -> end(DtlsState.Closed)
            TlsAlert.Fatal -> fail(DtlsFailureReason.HandshakeFailure)
            TlsAlert.Ignorable -> Unit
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
        // reassembler copies it into its own assembly buffer, so the borrow is spent the moment `offer`
        // returns; releasing it is what stops one inbound handshake message pinning one chunk for good.
        try {
            processFragments(fragments, origin, out, now)
        } finally {
            for (fragment in fragments) fragment.fragmentBody.freeIfNeeded()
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
     * Whether [fragment] may reach the reassembler. The hellos travel in clear text and everything else is protected; once
     * there are keys, clear text cannot add to the handshake any more. After the handshake no message is taken at all: one
     * the peer has sent before means that it lost our last flight, anything else is dropped (there is no renegotiation).
     */
    private fun isAdmissible(
        fragment: HandshakeFragment,
        origin: FragmentOrigin,
    ): Boolean {
        val hello = fragment.msgType == HandshakeType.ClientHello || fragment.msgType == HandshakeType.ServerHello
        val rightEpoch = hello == (origin == FragmentOrigin.Unauthenticated)
        return when (phase) {
            is Dtls13Phase.AwaitServerHello -> rightEpoch && fragment.msgType != HandshakeType.ClientHello
            Dtls13Phase.AwaitClientHello, is Dtls13Phase.AwaitRetriedClientHello ->
                rightEpoch && fragment.msgType != HandshakeType.ServerHello
            is Dtls13Phase.AwaitEncryptedExtensions,
            is Dtls13Phase.AwaitCertificateRequest,
            is Dtls13Phase.AuthenticatingServer,
            is Dtls13Phase.AuthenticatingClient,
            -> rightEpoch && !hello
            is Dtls13Phase.Established -> {
                // In DTLS 1.3 the client sends the last flight, so only it may have to send it again. A finished
                // peer that answered too would be answered in turn, for ever where the round trip exceeds the limit on it.
                val repeated = rightEpoch && reassembler.isRetransmission(fragment)
                if (repeated && role == DtlsRole.Client) peerRetransmitAfterEstablished = true
                false
            }
            Dtls13Phase.NotStarted, is Dtls13Phase.Ended -> false
        }
    }

    /** The one place that says which message each phase takes. Everything else ends the handshake. */
    private fun handle(
        message: HandshakeMessage,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val type = message.msgType
        when (val current = phase) {
            is Dtls13Phase.AwaitServerHello ->
                if (type == HandshakeType.ServerHello) onServerHello(current, message, out, now) else unexpected()
            is Dtls13Phase.AwaitEncryptedExtensions ->
                if (type == HandshakeType.EncryptedExtensions) {
                    transcript.append(message)
                    phase = Dtls13Phase.AwaitCertificateRequest(current.keys)
                } else {
                    unexpected()
                }
            is Dtls13Phase.AwaitCertificateRequest ->
                if (type == HandshakeType.CertificateRequest) {
                    transcript.append(message)
                    phase = Dtls13Phase.AuthenticatingServer(current.keys, PeerProof.AwaitCertificate)
                } else {
                    unexpected()
                }
            is Dtls13Phase.AuthenticatingServer ->
                onPeerProof(
                    message,
                    current.proof,
                    context = SERVER_CONTEXT,
                    peerSecret = current.keys.serverSecret,
                    advance = { phase = Dtls13Phase.AuthenticatingServer(current.keys, it) },
                    confirmed = { peer ->
                        // The application keys cover ClientHello … server Finished, so not our own flight.
                        val application = applicationKeys(current.keys)
                        sendClientAuthFlight(current.keys, out, now)
                        establish(peer, current.keys, application)
                    },
                )
            Dtls13Phase.AwaitClientHello ->
                if (type == HandshakeType.ClientHello) onClientHello(message, Retry.MayAsk, out, now) else unexpected()
            is Dtls13Phase.AwaitRetriedClientHello ->
                if (type == HandshakeType.ClientHello) onClientHello(message, Retry.Asked(current.group), out, now) else unexpected()
            is Dtls13Phase.AuthenticatingClient ->
                onPeerProof(
                    message,
                    current.proof,
                    context = CLIENT_CONTEXT,
                    peerSecret = current.keys.clientSecret,
                    advance = { phase = Dtls13Phase.AuthenticatingClient(current.keys, current.application, it) },
                    confirmed = { peer -> establish(peer, current.keys, current.application) },
                )
            Dtls13Phase.NotStarted, is Dtls13Phase.Established, is Dtls13Phase.Ended -> Unit
        }
    }

    private fun unexpected() = fail(DtlsFailureReason.HandshakeFailure)

    /** Certificate, CertificateVerify, Finished: the same three steps in both roles (RFC 8446 section 4.4). */
    private inline fun onPeerProof(
        message: HandshakeMessage,
        proof: PeerProof,
        context: String,
        peerSecret: ReadBuffer,
        advance: (PeerProof) -> Unit,
        confirmed: (AuthenticatedPeer) -> Unit,
    ) {
        when (proof) {
            PeerProof.AwaitCertificate -> {
                if (message.msgType != HandshakeType.Certificate) return unexpected()
                val der = Tls13Bodies.parseCertificate13(message.body) ?: return fail(DtlsFailureReason.PeerCertificateMissing)
                val received =
                    try {
                        ReceivedCertificate.of(der, factory)
                    } finally {
                        der.freeIfNeeded()
                    }
                when (received) {
                    is Check.Passed -> advance(PeerProof.AwaitCertificateVerify(received.value))
                    Check.Refused -> return unexpected()
                }
                transcript.append(message)
            }
            is PeerProof.AwaitCertificateVerify -> {
                if (message.msgType != HandshakeType.CertificateVerify) return unexpected()
                when (val proven = verifyCertificate(message, proof.certificate, context)) {
                    is Check.Passed -> advance(PeerProof.AwaitFinished(proven.value))
                    Check.Refused -> return unexpected()
                }
                transcript.append(message)
            }
            is PeerProof.AwaitFinished -> {
                if (message.msgType != HandshakeType.Finished) return unexpected()
                when (val peer = verifyFinished(message, proof.certificate, peerSecret)) {
                    is Check.Passed -> {
                        transcript.append(message)
                        confirmed(peer.value)
                    }
                    Check.Refused -> return unexpected()
                }
            }
        }
    }

    // ── client role ────────────────────────────────────────────────────────────────────────────

    private fun onServerHello(
        current: Dtls13Phase.AwaitServerHello,
        message: HandshakeMessage,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val sh = ServerHello.parse(message.body) ?: return fail(DtlsFailureReason.HandshakeFailure)
        // Every field of `sh` is a view over `message.body`, and nothing below keeps one. The reject paths are
        // many and all reachable from the wire, so the release lives in one `finally` rather than on each.
        try {
            handleServerHello(current, message, sh, out, now)
        } finally {
            sh.releaseViews()
        }
    }

    /**
     * The ServerHello proper, or the HelloRetryRequest that looks like one. Keeps no view of [sh].
     */
    private fun handleServerHello(
        current: Dtls13Phase.AwaitServerHello,
        message: HandshakeMessage,
        sh: ServerHello,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        // A ServerHello whose Random is the HelloRetryRequest sentinel is an HRR, not a real
        // ServerHello — handle the group retry before any key-schedule work (RFC 8446 §4.1.4).
        if (Tls13Bodies.isHelloRetryRandom(sh.random)) return handleHelloRetryRequest(current, message, sh, out, now)
        val versionExt = sh.extensions.firstOrNull { it.type.value == ExtensionType.SupportedVersions.value }
        if (versionExt == null || Tls13Bodies.selectedVersion(versionExt.body) != ProtocolVersion.Dtls13.value) {
            // We offered DTLS 1.3 but the peer selected a lower version (checked BEFORE the cipher
            // suite, so a genuine 1.2 ServerHello is diagnosed as a downgrade, not a cipher mismatch).
            // RFC 8446 §4.1.3: a 1.3-capable server that negotiates down stamps its Random with the
            // downgrade sentinel, so its presence means our 1.3 offer was stripped by an attacker.
            return fail(
                if (carriesDowngradeSentinel(sh.random)) {
                    DtlsFailureReason.DowngradeDetected
                } else {
                    DtlsFailureReason.HandshakeFailure
                },
            )
        }
        if (sh.cipherSuite.value != CipherSuiteId.TlsAes128GcmSha256.value) return fail(DtlsFailureReason.HandshakeFailure)
        val ksExt =
            sh.extensions.firstOrNull { it.type.value == ExtensionType.KeyShare.value }
                ?: return fail(DtlsFailureReason.HandshakeFailure)
        val serverShare = Tls13Bodies.parseKeyShareServerHello(ksExt.body) ?: return fail(DtlsFailureReason.HandshakeFailure)
        val secret =
            try {
                // The real ServerHello MUST key_share the group we actually key-shared — our preferred group in
                // the 1-RTT case, or the HRR-requested group after a retry.
                if (serverShare.group != current.offer.group.namedGroup) return fail(DtlsFailureReason.HandshakeFailure)
                current.offer.ecdhe.agree(serverShare.point)
            } finally {
                serverShare.releaseViews()
            }
        when (secret) {
            is Check.Passed -> {
                transcript.append(message)
                val keys = handshakeKeys(secret.value)
                current.offer.release()
                phase = Dtls13Phase.AwaitEncryptedExtensions(keys)
                reassembler.discardUnauthenticated()
            }
            Check.Refused -> fail(DtlsFailureReason.HandshakeFailure)
        }
    }

    /** The HelloRetryRequest cookie the second ClientHello has to echo (RFC 8446 section 4.2.2). */
    private sealed interface Cookie {
        data object None : Cookie

        class Echo(
            val value: ReadBuffer,
        ) : Cookie
    }

    private fun sendClientHello(
        offer: KeyOffer,
        retry: RetryAllowance,
        cookie: Cookie,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        phase = Dtls13Phase.AwaitServerHello(offer, retry)
        val extensions = mutableListOf<Extension>()
        // Advertise EVERY supported group (the key-shared/preferred one first) but key_share only the
        // preferred group — the browser-matching offer. A server that prefers a later group answers with a
        // HelloRetryRequest for it (handled below); a server that accepts our key_share completes in 1-RTT.
        extensions += Tls13Bodies.supportedGroupsClientHello(offeredGroups(offer.group), factory)
        extensions += signatureAlgorithmsExtension()
        extensions += Tls13Bodies.supportedVersionsClientHello(factory)
        extensions += Tls13Bodies.keyShareClientHello(offer.group.namedGroup, offer.ecdhe.localPublicPoint, factory)
        when (cookie) {
            Cookie.None -> Unit
            is Cookie.Echo -> extensions += Extension(ExtensionType.Cookie, cookie.value)
        }
        val legacySessionId = empty()
        val legacyCookie = empty() // DTLS 1.3 carries no legacy cookie; return-routability is the extension
        val ch =
            buildBody {
                ClientHello(
                    ProtocolVersion.Dtls12, // legacy_version; the real version is in supported_versions
                    localRandom,
                    legacySessionId,
                    legacyCookie,
                    listOf(CipherSuiteId.TlsAes128GcmSha256),
                    extensions,
                ).bodyInto(it)
            }
        // Every part of the hello is copied into `ch` by `bodyInto`, so this is their last reader. The cookie is
        // the exception: it is a view over the HelloRetryRequest, whose handler releases it.
        legacySessionId.freeIfNeeded()
        legacyCookie.freeIfNeeded()
        for (extension in extensions) {
            if (extension.type.value != ExtensionType.Cookie.value) extension.body.freeIfNeeded()
        }
        emitFlight(listOf(plain(HandshakeType.ClientHello, ch)), out, now)
    }

    /**
     * Our offered `supported_groups`, preferred (key-shared) group first — the browser-matching order.
     *
     * Filtered to what this runtime can actually do. Advertising a group we cannot perform invites a
     * HelloRetryRequest naming it, which we would then have to fail — turning a working handshake into a
     * dead one for no reason. On a runtime without X25519 (every Android, so far as the probe can tell)
     * this correctly offers P-256 alone.
     */
    private fun offeredGroups(first: KeyExchangeGroup): List<NamedGroup> {
        val preferred = first.namedGroup
        val available = availableGroups.map { it.namedGroup }
        val rest = available.filter { it.value != preferred.value }
        return listOf(preferred) + rest
    }

    /**
     * Consume a HelloRetryRequest (RFC 8446 §4.1.4): the server accepted DTLS 1.3 but wants a different
     * (EC)DHE group than we key-shared. Collapse the transcript over ClientHello1 into the synthetic
     * message_hash, adopt the requested group, regenerate our ephemeral key, and re-send a second
     * ClientHello. Exactly one HRR is allowed, and the requested group must be one we offered but did not
     * already key_share — otherwise it is fatal.
     */
    private fun handleHelloRetryRequest(
        current: Dtls13Phase.AwaitServerHello,
        message: HandshakeMessage,
        sh: ServerHello,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        if (current.retry == RetryAllowance.Used) return fail(DtlsFailureReason.HandshakeFailure) // a second HRR is illegal
        val versionExt = sh.extensions.firstOrNull { it.type.value == ExtensionType.SupportedVersions.value }
        if (versionExt == null || Tls13Bodies.selectedVersion(versionExt.body) != ProtocolVersion.Dtls13.value) {
            return fail(DtlsFailureReason.HandshakeFailure)
        }
        val ksExt =
            sh.extensions.firstOrNull { it.type.value == ExtensionType.KeyShare.value }
                ?: return fail(DtlsFailureReason.HandshakeFailure)
        val selected = Tls13Bodies.parseKeyShareSelectedGroup(ksExt.body) ?: return fail(DtlsFailureReason.HandshakeFailure)
        val requested = selected.toKeyExchangeGroupOrNull() ?: return fail(DtlsFailureReason.HandshakeFailure)
        // The requested group must be one we advertised, and MUST differ from the one we already key-shared
        // (a HRR for a group we already offered a share for is a protocol error — RFC 8446 §4.1.4).
        if (requested == current.offer.group) return fail(DtlsFailureReason.HandshakeFailure)
        // Transcript: message_hash(ClientHello1) ‖ HelloRetryRequest ‖ ClientHello2 ‖ … (RFC 8446 §4.4.1).
        transcript.collapseToMessageHash()
        transcript.append(message)
        // A server may only retry us into a group we advertised, and `offeredGroups()` now advertises only
        // what this runtime can do — so a request outside that set is the peer ignoring our offer, not a
        // capability problem. Reject it as a protocol error rather than attempting a key we cannot make.
        if (requested !in availableGroups) return fail(DtlsFailureReason.HandshakeFailure)
        // Adopt the requested group and regenerate the ephemeral key for its curve.
        val cookieExt = sh.extensions.firstOrNull { it.type == ExtensionType.Cookie }
        when (val offer = keyOffer(requested)) {
            is Check.Passed -> {
                current.offer.release()
                val cookie = if (cookieExt == null) Cookie.None else Cookie.Echo(cookieExt.body)
                sendClientHello(offer.value, RetryAllowance.Used, cookie, out, now)
            }
            Check.Refused -> fail(DtlsFailureReason.BackendUnavailable)
        }
    }

    private fun sendClientAuthFlight(
        keys: HandshakeKeys,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val flight = mutableListOf<FlightItem>()
        val certBody = buildBody { Tls13Bodies.certificate13Body(certificate.derEncoded, it) }
        flight += protected(HandshakeType.Certificate, certBody, keys)
        flight += buildCertificateVerify(CLIENT_CONTEXT, keys)
        flight += buildFinished(keys.clientSecret, keys)
        emitFlight(flight, out, now)
    }

    // ── server role ────────────────────────────────────────────────────────────────────────────

    /** Whether we may still answer a ClientHello with a HelloRetryRequest, or which group ours asked for. */
    private sealed interface Retry {
        data object MayAsk : Retry

        class Asked(
            val group: KeyExchangeGroup,
        ) : Retry
    }

    private fun onClientHello(
        message: HandshakeMessage,
        retry: Retry,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val ch = ClientHello.parse(message.body) ?: return fail(DtlsFailureReason.HandshakeFailure)
        // As on the client side: every field of `ch` is a view over `message.body`, and the rejects below are all
        // reachable from the wire — so one `finally` rather than a release on each.
        try {
            handleClientHello(message, ch, retry, out, now)
        } finally {
            ch.releaseViews()
        }
    }

    private fun handleClientHello(
        message: HandshakeMessage,
        ch: ClientHello,
        retry: Retry,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        if (ch.cipherSuites.none { it.value == CipherSuiteId.TlsAes128GcmSha256.value }) {
            return fail(DtlsFailureReason.HandshakeFailure)
        }
        val ksExt =
            ch.extensions.firstOrNull { it.type.value == ExtensionType.KeyShare.value }
                ?: return fail(DtlsFailureReason.HandshakeFailure)
        val clientShare = Tls13Bodies.parseKeyShareClientHello(ksExt.body) ?: return fail(DtlsFailureReason.HandshakeFailure)
        try {
            when (retry) {
                Retry.MayAsk -> {
                    // If the client key-shared a different group than the one we prefer but DID advertise ours in
                    // supported_groups, ask it to retry (RFC 8446 §4.1.4). `preferredGroup` is the group this
                    // runtime can honour, not merely the configured one.
                    val preferred = preferredGroup ?: return fail(DtlsFailureReason.BackendUnavailable)
                    val sgExt = ch.extensions.firstOrNull { it.type.value == ExtensionType.SupportedGroups.value }
                    val clientOffersPreferred = sgExt != null && Tls13Bodies.supportedGroupsContains(sgExt.body, preferred.namedGroup)
                    if (clientShare.group != preferred.namedGroup && clientOffersPreferred) {
                        // Transcript over CH1 collapses to message_hash before the HRR (RFC 8446 §4.4.1).
                        transcript.append(message)
                        transcript.collapseToMessageHash()
                        sendHelloRetryRequest(preferred, out, now)
                        phase = Dtls13Phase.AwaitRetriedClientHello(preferred)
                        return
                    }
                }
                is Retry.Asked ->
                    if (clientShare.group != retry.group.namedGroup) return fail(DtlsFailureReason.HandshakeFailure)
            }
            // Adopt whichever supported group the client key-shared. `availableGroups` rather than the full enum: a
            // group we recognise but cannot perform is not one we may adopt.
            val shared = clientShare.group.toKeyExchangeGroupOrNull() ?: return fail(DtlsFailureReason.HandshakeFailure)
            if (shared !in availableGroups) return fail(DtlsFailureReason.BackendUnavailable)
            when (val offer = keyOffer(shared)) {
                is Check.Passed ->
                    try {
                        when (val secret = offer.value.ecdhe.agree(clientShare.point)) {
                            is Check.Passed -> {
                                transcript.append(message)
                                sendServerFlight(offer.value, secret.value, out, now)
                            }
                            Check.Refused -> fail(DtlsFailureReason.HandshakeFailure)
                        }
                    } finally {
                        offer.value.release()
                    }
                Check.Refused -> fail(DtlsFailureReason.BackendUnavailable)
            }
        } finally {
            clientShare.releaseViews()
        }
    }

    /**
     * Emit a HelloRetryRequest (RFC 8446 §4.1.4): a plaintext ServerHello (epoch 0) whose `Random` is the
     * fixed HRR sentinel, carrying `supported_versions` (DTLS 1.3) and a `key_share` naming the group we
     * want. No key schedule runs — the real ServerHello follows the client's retried ClientHello.
     */
    private fun sendHelloRetryRequest(
        group: KeyExchangeGroup,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val hrr =
            buildBody {
                ServerHello(
                    ProtocolVersion.Dtls12,
                    Tls13Bodies.helloRetryRandom(factory),
                    empty(),
                    CipherSuiteId.TlsAes128GcmSha256,
                    listOf(
                        Tls13Bodies.supportedVersionsServerHello(factory),
                        Tls13Bodies.keyShareHelloRetryRequest(group.namedGroup, factory),
                    ),
                ).bodyInto(it)
            }
        emitFlight(listOf(plain(HandshakeType.ServerHello, hrr)), out, now)
    }

    private fun sendServerFlight(
        offer: KeyOffer,
        ecdheSecret: PlatformBuffer,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        // ServerHello is plaintext (epoch 0); it triggers the handshake keys.
        val legacySessionId = empty()
        val serverExtensions =
            listOf(
                Tls13Bodies.supportedVersionsServerHello(factory),
                Tls13Bodies.keyShareServerHello(offer.group.namedGroup, offer.ecdhe.localPublicPoint, factory),
            )
        val sh =
            buildBody {
                ServerHello(
                    ProtocolVersion.Dtls12,
                    localRandom,
                    legacySessionId,
                    CipherSuiteId.TlsAes128GcmSha256,
                    serverExtensions,
                ).bodyInto(it)
            }
        // Copied into `sh` above; nothing retains them (see the ClientHello twin).
        legacySessionId.freeIfNeeded()
        for (extension in serverExtensions) extension.body.freeIfNeeded()
        val flight = mutableListOf<FlightItem>()
        flight += plain(HandshakeType.ServerHello, sh)
        val keys = handshakeKeys(ecdheSecret)
        // The rest of the flight is protected under the handshake traffic keys (epoch 2).
        flight += protected(HandshakeType.EncryptedExtensions, Tls13Bodies.encryptedExtensionsEmpty(factory), keys)
        flight += protected(HandshakeType.CertificateRequest, Tls13Bodies.certificateRequest13Body(factory), keys)
        val certBody = buildBody { Tls13Bodies.certificate13Body(certificate.derEncoded, it) }
        flight += protected(HandshakeType.Certificate, certBody, keys)
        flight += buildCertificateVerify(SERVER_CONTEXT, keys)
        flight += buildFinished(keys.serverSecret, keys)
        // The application keys cover ClientHello … server Finished.
        phase = Dtls13Phase.AuthenticatingClient(keys, applicationKeys(keys), PeerProof.AwaitCertificate)
        reassembler.discardUnauthenticated()
        emitFlight(flight, out, now)
    }

    // ── key schedule ─────────────────────────────────────────────────────────────────────────────

    /** Consumes [ecdheSecret]; the transcript has to end with the ServerHello. */
    private fun handshakeKeys(ecdheSecret: PlatformBuffer): HandshakeKeys {
        val hs =
            try {
                val early = schedule.earlySecret()
                try {
                    schedule.handshakeSecret(early, ecdheSecret)
                } finally {
                    // The Early Secret is a salt for one Extract; nothing downstream reads it again.
                    early.freeIfNeeded()
                }
            } finally {
                ecdheSecret.freeNativeMemory()
            }
        return withTranscriptHash { thChSh ->
            val clientSecret = schedule.deriveSecret(hs, Tls13KeySchedule.CLIENT_HANDSHAKE_LABEL, thChSh)
            val serverSecret = schedule.deriveSecret(hs, Tls13KeySchedule.SERVER_HANDSHAKE_LABEL, thChSh)
            val protection = protection(clientSecret, serverSecret)
            HandshakeKeys(schedule.masterSecret(hs), clientSecret, serverSecret, protection)
        }.also {
            // The Handshake Secret's only jobs were the two traffic secrets and the Master Secret, all taken above.
            hs.freeIfNeeded()
        }
    }

    /** The transcript has to end with the server's Finished. */
    private fun applicationKeys(keys: HandshakeKeys): ApplicationKeys =
        withTranscriptHash { thChSFin ->
            val clientSecret = schedule.deriveSecret(keys.master, Tls13KeySchedule.CLIENT_APPLICATION_LABEL, thChSFin)
            val serverSecret = schedule.deriveSecret(keys.master, Tls13KeySchedule.SERVER_APPLICATION_LABEL, thChSFin)
            // The exporter_master_secret is bound to the SAME transcript point (RFC 8446 §7.5).
            val exporterMaster = schedule.exporterMasterSecret(keys.master, thChSFin)
            val protection = protection(clientSecret, serverSecret)
            // Consumed by `protection`, which expands its own keys and IVs out of them, and never read again.
            clientSecret.freeIfNeeded()
            serverSecret.freeIfNeeded()
            ApplicationKeys(protection, exporterMaster)
        }

    private fun protection(
        clientSecret: ReadBuffer,
        serverSecret: ReadBuffer,
    ): Dtls13RecordProtection =
        when (role) {
            DtlsRole.Client -> Dtls13RecordProtection.fromTrafficSecrets(schedule, clientSecret, serverSecret, factory)
            DtlsRole.Server -> Dtls13RecordProtection.fromTrafficSecrets(schedule, serverSecret, clientSecret, factory)
        }

    override fun exportKeyingMaterial(
        label: String,
        context: ReadBuffer?,
        length: Int,
    ): ReadBuffer? {
        val established = phase as? Dtls13Phase.Established ?: return null
        return schedule.exportKeyingMaterial(established.application.exporterMaster, label, context, length)
    }

    private fun buildFinished(
        baseSecret: ReadBuffer,
        keys: HandshakeKeys,
    ): FlightItem = withTranscriptHash { hash -> protected(HandshakeType.Finished, schedule.verifyData(baseSecret, hash), keys) }

    private fun verifyFinished(
        message: HandshakeMessage,
        certificate: ProvenCertificate,
        baseSecret: ReadBuffer,
    ): Check<AuthenticatedPeer> {
        val expected = withTranscriptHash { schedule.verifyData(baseSecret, it) }
        return try {
            AuthenticatedPeer.confirm(certificate, expected, message.body)
        } finally {
            expected.freeIfNeeded()
        }
    }

    // ── CertificateVerify (RFC 8446 §4.4.3) ───────────────────────────────────────────────────────

    private fun buildCertificateVerify(
        context: String,
        keys: HandshakeKeys,
    ): FlightItem {
        val input = withTranscriptHash { certVerifyInput(context, it) }
        val raw = blockingSignatures().ops.signBlocking(certificate.signingKey, input)
        val derSig = if (ecdsaSignatureEncoding == EcdsaSignatureEncoding.Der) raw else ecdsaSignatureToDer(SignatureScheme.EcdsaP256, raw)
        val body = buildBody { CertificateVerify(SignatureSchemeId.EcdsaSecp256r1Sha256, derSig).bodyInto(it) }
        // The signed input, the raw r‖s signature and (where it differs) its DER re-encode are all spent
        // once the body carries the bytes. `raw === derSig` on targets that sign in DER already.
        input.freeIfNeeded()
        if (derSig !== raw) raw.freeIfNeeded()
        derSig.freeIfNeeded()
        return protected(HandshakeType.CertificateVerify, body, keys)
    }

    private fun verifyCertificate(
        message: HandshakeMessage,
        certificate: ReceivedCertificate,
        context: String,
    ): Check<ProvenCertificate> {
        val cv = CertificateVerify.parse(message.body) ?: return Check.Refused
        // The signature covers the transcript up to (not including) this CertificateVerify — the current hash.
        val signed = withTranscriptHash { certVerifyInput(context, it) }
        return try {
            ProvenCertificate.verify(certificate, signed, cv.signatureScheme, cv.signature, factory)
        } finally {
            signed.freeIfNeeded()
            cv.releaseViews()
        }
    }

    /** `64×0x20 ‖ context ‖ 0x00 ‖ transcriptHash` — the CertificateVerify signed content (RFC 8446 §4.4.3). */
    private fun certVerifyInput(
        context: String,
        transcriptHash: ReadBuffer,
    ): ReadBuffer {
        val out = factory.allocate((64 + context.length + 1 + transcriptHash.remaining()).bytes, ByteOrder.BIG_ENDIAN)
        repeat(64) { out.writeByte(0x20) }
        for (ch in context) out.writeByte(ch.code.toByte())
        out.writeByte(0) // NUL separator
        writeView(out, transcriptHash)
        out.resetForRead()
        return out
    }

    // ── flight assembly + record emission ─────────────────────────────────────────────────────────

    /**
     * Frame [body] as one handshake message, hash it into the transcript, and return its wire form.
     * **Consumes [body]** — the transcript keeps its own normalized encoding and the flight keeps the wire form,
     * so the caller's body is copied twice and then dead. Every message this FSM sends goes through here,
     * which is what makes one release cover them all rather than one per builder.
     */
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
    ): FlightItem = FlightItem.Plain(framed(msgType, body))

    private fun protected(
        msgType: HandshakeType,
        body: ReadBuffer,
        keys: HandshakeKeys,
    ): FlightItem = FlightItem.Protected(framed(msgType, body), keys.protection)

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

    private fun emitFlight(
        flight: List<FlightItem>,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        for (item in flight) out += emit(item)
        // The previous flight is superseded: it will never be retransmitted again, and this is the only
        // reference to its payloads. Overwriting the field without this leaked one buffer per flight — the
        // client's ClientHello, dropped the moment its auth flight replaced it.
        lastFlight?.forEach { it.payload.freeIfNeeded() }
        lastFlight = flight
        timer.sent(now)
    }

    private fun emit(item: FlightItem): ReadBuffer =
        when (item) {
            is FlightItem.Plain -> encode(DtlsRecord(ContentType.Handshake, ProtocolVersion.Dtls12, EPOCH_0, epoch0Seq++, item.payload))
            is FlightItem.Protected ->
                item.protection.seal(item.payload, ContentType.Handshake.value, EPOCH_HANDSHAKE, epoch2Seq++)
        }

    // ── terminal transitions ──────────────────────────────────────────────────────────────────────

    private fun establish(
        peer: AuthenticatedPeer,
        keys: HandshakeKeys,
        application: ApplicationKeys,
    ) {
        timer.stop()
        val state = DtlsState.Established(peer.fingerprint, DtlsVersion.Dtls13)
        phase = Dtls13Phase.Established(peer, keys, application, state)
    }

    private fun fail(reason: DtlsFailureReason) = end(DtlsState.Failed(reason))

    /** Terminal: the keys go now, so nothing after this can use them. */
    private fun end(state: DtlsState) {
        timer.stop()
        held.close()
        phase.release()
        phase = Dtls13Phase.Ended(state)
    }

    private fun isHandshaking(): Boolean = phase !is Dtls13Phase.Established && phase !is Dtls13Phase.Ended

    private fun stateNow(): DtlsState =
        when (val p = phase) {
            is Dtls13Phase.Established -> p.state
            is Dtls13Phase.Ended -> p.state
            else -> DtlsState.Handshaking
        }

    private fun step(
        records: List<ReadBuffer>,
        appData: List<ReadBuffer>,
    ): DtlsStep = DtlsStep(records, appData, stateNow())

    // ── downgrade protection (RFC 8446 §4.1.3) ─────────────────────────────────────────────────────

    /** True if the last 8 bytes of a ServerHello [random] are a TLS-1.3 downgrade sentinel (`DOWNGRD\x01`/`\x00`). */
    private fun carriesDowngradeSentinel(random: ReadBuffer): Boolean {
        if (random.remaining() != RANDOM_BYTES) return false
        val base = random.position() + RANDOM_BYTES - DOWNGRADE_SENTINEL_PREFIX.size - 1
        for (i in DOWNGRADE_SENTINEL_PREFIX.indices) {
            if (random.u8(base + i) != DOWNGRADE_SENTINEL_PREFIX[i]) return false
        }
        val last = random.u8(base + DOWNGRADE_SENTINEL_PREFIX.size)
        return last == 0x01 || last == 0x00
    }

    // ── (EC)DHE group ⇄ wire NamedGroup / buffer-crypto curve mapping ──────────────────────────────

    private val KeyExchangeGroup.namedGroup: NamedGroup
        get() =
            when (this) {
                KeyExchangeGroup.X25519 -> NamedGroup.X25519
                KeyExchangeGroup.Secp256r1 -> NamedGroup.Secp256r1
            }

    private val KeyExchangeGroup.agreementCurve: KeyAgreementCurve
        get() =
            when (this) {
                KeyExchangeGroup.X25519 -> KeyAgreementCurve.X25519
                KeyExchangeGroup.Secp256r1 -> KeyAgreementCurve.P256
            }

    /** The negotiable group for a supported wire [NamedGroup] (used by the server on the ClientHello), or null. */
    private fun NamedGroup.toKeyExchangeGroupOrNull(): KeyExchangeGroup? =
        when (value) {
            NamedGroup.X25519.value -> KeyExchangeGroup.X25519
            NamedGroup.Secp256r1.value -> KeyExchangeGroup.Secp256r1
            else -> null
        }

    private fun signatureAlgorithmsExtension(): Extension {
        val body = factory.allocate(4.bytes, ByteOrder.BIG_ENDIAN)
        body.writeShort(2)
        body.writeShort(SignatureSchemeId.EcdsaSecp256r1Sha256.value.toShort())
        body.resetForRead()
        return Extension(ExtensionType.SignatureAlgorithms, body)
    }

    // ── small buffer helpers ───────────────────────────────────────────────────────────────────────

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

    private fun empty(): ReadBuffer {
        val b = factory.allocate(1.bytes, ByteOrder.BIG_ENDIAN)
        b.resetForRead()
        b.setLimit(0)
        return b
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
        const val EPOCH_HANDSHAKE = 2
        const val EPOCH_APP = 3
        const val DTLS_EPOCH_OFFSET = 3
        const val DTLS_LENGTH_OFFSET = 11 // uint16 length in the 13-byte plaintext record header
        const val MAX_MESSAGE_BYTES = 4096
        const val SERVER_CONTEXT = "TLS 1.3, server CertificateVerify"
        const val CLIENT_CONTEXT = "TLS 1.3, client CertificateVerify"

        // Every (EC)DHE group this stack offers, in preference order (X25519 first, browser-matching). The
        // client lists all of these in supported_groups; the key_share carries only the configured group.
        val ALL_GROUPS: List<NamedGroup> = listOf(NamedGroup.X25519, NamedGroup.Secp256r1)

        // "DOWNGRD" — the fixed prefix of the RFC 8446 §4.1.3 downgrade sentinel; the final byte is 0x01
        // (server negotiated TLS/DTLS 1.2) or 0x00 (≤ 1.1). Modelled as a List (no primitive array, directive #1).
        val DOWNGRADE_SENTINEL_PREFIX: List<Int> = listOf(0x44, 0x4F, 0x57, 0x4E, 0x47, 0x52, 0x44)
    }
}

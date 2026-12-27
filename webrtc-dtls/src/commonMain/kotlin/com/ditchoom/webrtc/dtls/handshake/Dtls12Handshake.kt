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
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.DtlsEnd.Failed.Peer.BrokeOff
import com.ditchoom.webrtc.dtls.DtlsException
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.DtlsVersion
import com.ditchoom.webrtc.dtls.ExpectedPeer
import com.ditchoom.webrtc.dtls.crypto.Dtls12RecordProtection
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange
import com.ditchoom.webrtc.dtls.crypto.KeyAgreements
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.crypto.Tls12KeySchedule
import com.ditchoom.webrtc.dtls.wire.Arrival
import com.ditchoom.webrtc.dtls.wire.CertificateMessage
import com.ditchoom.webrtc.dtls.wire.CertificateRequest
import com.ditchoom.webrtc.dtls.wire.CertificateVerify
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.ClientKeyExchange
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.HeldRecords
import com.ditchoom.webrtc.dtls.wire.HelloVerifyRequest
import com.ditchoom.webrtc.dtls.wire.NamedGroup
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.Said
import com.ditchoom.webrtc.dtls.wire.ServerHello
import com.ditchoom.webrtc.dtls.wire.ServerKeyExchange
import com.ditchoom.webrtc.dtls.wire.SignatureSchemeId
import com.ditchoom.webrtc.dtls.wire.SrtpProtectionProfile
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.TlsAlert
import com.ditchoom.webrtc.dtls.wire.copyOf
import com.ditchoom.webrtc.dtls.wire.releaseDecodedViews
import com.ditchoom.webrtc.dtls.wire.u16
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The sans-io DTLS 1.2 handshake state machine for `TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256` (RFC 6347 +
 * RFC 5246 + RFC 8422) — the pure-Kotlin core the [com.ditchoom.webrtc.dtls.DtlsEngine] drives. Caller
 * clocked (`now`), no coroutine, no I/O, no wall clock; the driver feeds it inbound datagrams and
 * a virtual clock and puts the returned records on the wire.
 *
 * WebRTC is **mutually authenticated** (RFC 8827: each peer presents a certificate and both fingerprints
 * are in the SDP), so both sides send a Certificate + CertificateVerify. Our server asks for no cookie; our client answers one that does,
 * as Pion's does (RFC 6347 section 4.2.1):
 * ```
 *   client → ClientHello
 *  [server → HelloVerifyRequest
 *   client → ClientHello with the cookie]
 *   server → ServerHello, Certificate, ServerKeyExchange, CertificateRequest, ServerHelloDone
 *   client → Certificate, ClientKeyExchange, CertificateVerify, [ChangeCipherSpec], Finished
 *   server → [ChangeCipherSpec], Finished
 * ```
 * Uses the RFC 7627 extended master secret when both peers advertise it. The record layer is plaintext
 * in epoch 0 and AES-128-GCM in epoch 1 (from the ChangeCipherSpec on).
 *
 * All but the two Finished travel in clear text, so until the peer has proven what it said, that part is a search over [Candidates].
 */
internal class Dtls12Handshake(
    private val config: DtlsConfig,
    private val role: DtlsRole,
    // The engine's long-lived identity: generated once at [DtlsEngine] construction (so its
    // fingerprint is readable before the role is known) and reused for every handshake attempt. The
    // engine owns its lifecycle, so this class never closes it.
    private val certificate: SelfSignedCertificate,
    private val trials: Trials = Trials(),
    private val beginning: Beginning = Beginning.OwnHello,
    private val numbers: ClearTextNumbers = ClearTextNumbers(),
    private val rounds: Rounds = Rounds.CountedHere,
    private val agreements: KeyAgreements = KeyAgreements.OfThisRuntime,
    private val expected: () -> ExpectedPeer = { ExpectedPeer.NotKnownYet },
) : DtlsHandshakeFsm {
    private val factory: BufferFactory = config.bufferFactory
    private val random = config.random
    private val keySchedule = Tls12KeySchedule(factory)

    /** A Finished that overtook the message its keys come from. */
    private val held = HeldRecords(factory)

    /** Our pairs, made when they are needed: the server chooses the group. One for each, so that a way that comes again says what it said before. */
    private val pairs = HashMap<NamedGroup, EcdheKeyExchange>()

    /** The groups that our hello names. */
    private val groups: List<NamedGroup> =
        when (beginning) {
            Beginning.OwnHello -> listOf(NamedGroup.Secp256r1)
            is Beginning.HelloForBoth ->
                listOf(NamedGroup.Secp256r1, NamedGroup.X25519).filter { EcdheKeyExchange.isAvailable(curveOf(it), agreements) }
        }

    private fun pair(group: NamedGroup): EcdheKeyExchange =
        pairs.getOrPut(group) {
            EcdheKeyExchange.generateOrNull(curveOf(group), agreements) ?: throw DtlsException(DtlsEnd.Failed.Here.NoKeyAgreement)
        }

    private fun curveOf(group: NamedGroup) = if (group == NamedGroup.X25519) KeyAgreementCurve.X25519 else KeyAgreementCurve.P256

    private var hello: OurHello = OurHello.None

    /** The extensions of our hello: a server may answer these and no other. */
    private val offered: Set<ExtensionType> =
        HelloForDtls12.EXTENSIONS + if (beginning is Beginning.HelloForBoth) Tls13Bodies.OFFERED_EXTENSIONS else emptySet()

    private var phase: Dtls12Phase = Dtls12Phase.NotStarted

    /**
     * Our hello random. RFC 8446 §4.1.3 downgrade protection: a server that CAN speak DTLS 1.3 but is negotiating 1.2
     * stamps the last 8 bytes with the "DOWNGRD\x01" sentinel, so a 1.3-capable client that offered 1.3 can detect an
     * attacker who stripped that offer.
     */
    private val localRandom: ReadBuffer =
        when (beginning) {
            is Beginning.HelloForBoth -> ClientHello.randomOf(beginning.hello, factory)
            Beginning.OwnHello ->
                randomBytes(RANDOM_BYTES).let { random ->
                    if (role == DtlsRole.Server && config.enableDtls13) {
                        stampDowngradeSentinel(random).also { random.freeIfNeeded() }
                    } else {
                        random
                    }
                }
        }

    // ── record send state: monotonic seq per epoch (retransmits reuse epochs, get fresh seqs). One count for all candidates, because
    //    two of them can have the same keys and no key may seal two records under one number. ─────
    private var epoch1Seq = 0L

    private var closed = false

    /** Every flight that may be sent again. */
    private val flights = ArrayList<Flight12>()
    private val timer = RetransmitTimer()

    // Set within one onDatagram when a handshake record arrives AFTER we reached Established — the peer is
    // still handshaking and retransmitting, i.e. our final flight was lost (in DTLS 1.2 the SERVER sends the
    // last flight, so this is the server side). RFC 6347 §4.2.4: retain + retransmit the last flight, else a
    // lost final flight deadlocks. onDatagram sends it again when this is set.
    private var peerRetransmitAfterEstablished = false

    // The clock instant of our most recent post-Established last-flight retransmit. Rate-limits that
    // response (below) to at most once per the timer's initial interval so two finished peers cannot echo each other's
    // re-sent flights forever: a genuinely lost final flight draws the peer's timer-spaced (≥ 1 s) retransmit
    // — each still answered — but the peer's immediate echo of our own re-send (sub-RTT ≪ 1 s) is suppressed,
    // so the mutual handshake-record storm dies after one exchange instead of starving the SCTP handshake
    // riding above (the impaired-lane stall the DTLS+SCTP repro caught).
    private var lastEstablishedResendAt: Instant? = null

    // ── public sans-io surface (mirrors DtlsEngine) ──────────────────────────────────────────────

    override fun start(now: Instant): DtlsStep {
        check(phase == Dtls12Phase.NotStarted) { "start() called twice" }
        val out = mutableListOf<ReadBuffer>()
        val conversation = Conversation(TranscriptHash(factory))
        val first =
            when (role) {
                DtlsRole.Client ->
                    Candidate12(
                        conversation,
                        Dtls12Step.AwaitServerHello,
                        when (beginning) {
                            Beginning.OwnHello -> clientHelloFlight(conversation, out, now)
                            is Beginning.HelloForBoth -> sentAlready(conversation, beginning.hello, now)
                        },
                        Candidate.Origin.Beginning,
                    )
                DtlsRole.Server -> Candidate12(conversation, Dtls12Step.AwaitClientHello, SILENCE, Candidate.Origin.Beginning)
            }
        phase =
            Dtls12Phase.InClearText(
                Candidates(
                    first,
                    ClearTextMessages(factory, parses = ::parses),
                    trials,
                    { trials.rounds },
                    repetitionsNeeded =
                        if (role ==
                            DtlsRole.Client
                        ) {
                            2
                        } else {
                            0
                        },
                ),
            )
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
        processRecords(datagram, out, appData, now, Source.Wire)
        retryHeld(out, appData, now)
        // Retransmit our last flight if the peer is still handshaking after we established (RFC 6347 §4.2.4),
        // rate-limited to once per the timer's initial interval so two finished peers don't echo forever (see the field).
        val established = phase as? Dtls12Phase.Established
        if (peerRetransmitAfterEstablished && established != null) {
            val last = lastEstablishedResendAt
            if (last == null || now - last >= timer.initial) {
                for (item in established.settled.flight.items) out += emit(item)
                lastEstablishedResendAt = now
            }
        }
        // Keep our retransmit timer armed while still handshaking with an unacked flight: an answer
        // drops it, so a PARTIAL peer flight would otherwise leave us with progress but no
        // timer — we would stop retransmitting and deadlock on a lost final message. Reset to the initial
        // interval since new handshake bytes are genuine progress.
        if (toRepeat().isNotEmpty() && timer.deadline == null) timer.restart(now)
        return step(out, appData)
    }

    /** The ways that have keys no held record was tried with. */
    private val newlyKeyed = ArrayList<Candidate12>()

    private sealed interface Source {
        data object Wire : Source

        /** Held already, and tried with every key but those of [untried]. */
        class Held(
            val untried: List<Candidate12>,
        ) : Source
    }

    private fun retryHeld(
        out: MutableList<ReadBuffer>,
        appData: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        while (newlyKeyed.isNotEmpty()) {
            val source = Source.Held(newlyKeyed.toList())
            newlyKeyed.clear()
            held.retry { processRecords(it, out, appData, now, source) }
        }
        if (phase !is Dtls12Phase.InClearText) {
            held.retry { processRecords(it, out, appData, now, Source.Held(emptyList())) } // the peer is proven by a message in clear text
            held.close() // no other keys will come
        }
    }

    /** Whether every record in [datagram] was used, or dropped. */
    private fun processRecords(
        datagram: ReadBuffer,
        out: MutableList<ReadBuffer>,
        appData: MutableList<ReadBuffer>,
        now: Instant,
        source: Source,
    ): Boolean {
        val records = DtlsRecord.decodeAll(datagram) ?: return true
        var used = true
        // Each `rec.fragment` is a view over `datagram` — a reference on a pooled chunk, and this loop's to
        // return.
        try {
            var start = datagram.position()
            for (rec in records) {
                val end = start + rec.wireSize
                when (rec.contentType) {
                    ContentType.Handshake ->
                        when (rec.epoch) {
                            EPOCH_0 ->
                                withFragments(
                                    rec.fragment,
                                ) { onClearText(it, Arrival(rec.sequenceNumber, now, trials.rounds), out, now) }
                            EPOCH_1 ->
                                if (onSealedHandshake(rec, source, out, now) == Opening.NoKeysYet) {
                                    used = false
                                    if (source == Source.Wire) held.hold(datagram, start, end)
                                }
                            else -> Unit // there is no third epoch without renegotiation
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
        return used
    }

    override fun onTimeout(now: Instant): DtlsStep {
        val deadline = timer.deadline ?: return step(emptyList(), emptyList())
        val items = toRepeat()
        if (items.isEmpty() || now < deadline) return step(emptyList(), emptyList())
        val out = items.map { emit(it) }
        timer.repeated(now)
        if (rounds == Rounds.CountedAbove) return step(out, emptyList())
        trials.timerFired()
        val more = goOn(now)
        return DtlsStep(out + more.records, more.applicationData, more.state)
    }

    /** Whether anything the server said was of any use here. */
    val hasHeardTheServer: Boolean get() = (phase as? Dtls12Phase.InClearText)?.let { it.candidates.all.size > 1 } ?: true

    enum class FirstHelloRepeatedBy { Us, TheOther }

    /** The first hello of [Beginning.HelloForBoth] is one for both handshakes, so one of them says it again. */
    var firstHelloRepeatedBy = if (beginning is Beginning.HelloForBoth) FirstHelloRepeatedBy.TheOther else FirstHelloRepeatedBy.Us

    private fun isRepeatedByUs(flight: Flight12) = firstHelloRepeatedBy == FirstHelloRepeatedBy.Us || flight !== flights.firstOrNull()

    /** What the timer is for: nothing once the handshake is over. */
    private fun toRepeat(): List<FlightItem12> =
        when (val p = phase) {
            is Dtls12Phase.InClearText ->
                p.candidates
                    .toRepeat(timer.repetitions)
                    .filter(::isRepeatedByUs)
                    .flatMap { it.items }
            is Dtls12Phase.AwaitFinished -> p.settled.flight.items
            Dtls12Phase.NotStarted, is Dtls12Phase.Established, is Dtls12Phase.Ended -> emptyList()
        }

    override fun sealApplicationData(
        applicationData: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        val established = phase as? Dtls12Phase.Established ?: return step(emptyList(), emptyList())
        val seq = epoch1Seq++
        val protection = established.settled.keys.protection
        val fragment = protection.seal(applicationData, EPOCH_1, seq, ContentType.ApplicationData.value, DTLS12)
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
     * to [DtlsEnd.Closed]. Best-effort per RFC 6347 §4.1 — DTLS does not wait for the peer's reply.
     */
    override fun beginClose(now: Instant): DtlsStep {
        if (phase is Dtls12Phase.Ended) return step(emptyList(), emptyList())
        val out = mutableListOf<ReadBuffer>()
        (phase as? Dtls12Phase.Established)?.let { established ->
            val alert =
                buildBody {
                    it.writeByte(1) // level = warning
                    it.writeByte(0) // description = close_notify
                }
            val seq = epoch1Seq++
            val fragment =
                established.settled.keys.protection
                    .seal(alert, EPOCH_1, seq, ContentType.Alert.value, DTLS12)
            out += encode(DtlsRecord(ContentType.Alert, ProtocolVersion.Dtls12, EPOCH_1, seq, fragment))
            // Both are spent: `seal` copies the plaintext rather than consuming it (the flight path
            // re-seals the same payload per retransmit, so it cannot), and `encode` copies the sealed
            // fragment into the record. Nothing retransmits a close_notify.
            alert.freeIfNeeded()
            fragment.freeIfNeeded()
        }
        end(DtlsEnd.Closed)
        return step(out, emptyList())
    }

    override fun nextDeadline(now: Instant): Instant? = if (toRepeat().isEmpty()) null else timer.deadline

    override val standing: DtlsHandshakeFsm.Standing
        get() =
            when (val p = phase) {
                Dtls12Phase.NotStarted -> DtlsHandshakeFsm.Standing.Unproven(Refusal.None)
                is Dtls12Phase.InClearText -> DtlsHandshakeFsm.Standing.Unproven(p.candidates.lastRefusal)
                is Dtls12Phase.AwaitFinished -> DtlsHandshakeFsm.Standing.Unproven(Refusal.None)
                is Dtls12Phase.Established -> DtlsHandshakeFsm.Standing.Proven
                is Dtls12Phase.Ended -> DtlsHandshakeFsm.Standing.Over
            }

    override fun pathMeasured(roundTrip: Duration) = timer.pathMeasured(roundTrip)

    override val hasOpenedKeys: Boolean get() = phase is Dtls12Phase.AwaitFinished || phase is Dtls12Phase.Established

    override fun exportKeyingMaterial(
        label: String,
        context: ReadBuffer?,
        length: Int,
    ): ReadBuffer? {
        val keys = (phase as? Dtls12Phase.Established)?.settled?.keys ?: return null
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
     * partial messages, and the flights kept for retransmission. Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        end(DtlsEnd.Closed)
        for (pair in pairs.values) pair.close()
        forgetHello()
        localRandom.freeIfNeeded()
    }

    private fun clientRandom(hellos: Hellos): ReadBuffer = if (role == DtlsRole.Client) localRandom else hellos.peerRandom

    private fun serverRandom(hellos: Hellos): ReadBuffer = if (role == DtlsRole.Server) localRandom else hellos.peerRandom

    // ── what comes in clear text ─────────────────────────────────────────────────────────────────

    private inline fun withFragments(
        handshakeBytes: ReadBuffer,
        take: (HandshakeFragment) -> Unit,
    ) {
        val fragments = HandshakeFragment.decodeAll(handshakeBytes) ?: return
        // Each fragment body is a `sliceOf` the record — a BORROW, and on a pooled buffer a reference. The
        // reassembler copies it, so the borrow is spent the moment `take` returns; releasing it is what
        // stops one inbound handshake message pinning one chunk for good.
        try {
            for (fragment in fragments) take(fragment)
        } finally {
            fragments.releaseDecodedViews()
        }
    }

    /** A clear-text record. Every handshake message but Finished travels in one, and Finished never does. */
    private fun onClearText(
        fragment: HandshakeFragment,
        arrival: Arrival,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        when (val current = phase) {
            is Dtls12Phase.InClearText -> {
                if (!isExpected(fragment)) return
                // A server is made for one ClientHello; another one gets a server of its own (DtlsEngine).
                if (role == DtlsRole.Server && fragment.messageSeq == 0 && current.candidates.all.size > 1) {
                    return current.candidates.note(fragment, arrival)
                }
                follow(current.candidates, current.candidates.offer(fragment, arrival) { at, said -> react(at, said, out, now) }, now)
            }
            // After the handshake no message is taken at all: one the peer has sent before means that it lost our last flight, anything
            // else is dropped (there is no renegotiation).
            is Dtls12Phase.Established ->
                if (fragment.msgType != HandshakeType.Finished) onMessageAfterTheEnd(current, fragment)
            Dtls12Phase.NotStarted, is Dtls12Phase.AwaitFinished, is Dtls12Phase.Ended -> Unit
        }
    }

    private fun follow(
        candidates: Candidates<Dtls12Step, Flight12>,
        outcome: Candidates.Outcome<Dtls12Step, Flight12>,
        now: Instant,
    ) {
        when (outcome) {
            is Candidates.Outcome.Proven -> {
                timer.answered(now)
                phase = Dtls12Phase.AwaitFinished(settle(candidates, outcome.right, outcome.by.keys), outcome.by.certificate)
            }
            // While there is a handshake in 1.3 beside this one, the server may be another one than who says this.
            is Candidates.Outcome.Hopeless -> if (firstHelloRepeatedBy == FirstHelloRepeatedBy.Us) fail(outcome.why)
            Candidates.Outcome.Advanced, Candidates.Outcome.NothingNew -> Unit
        }
    }

    /** [Trials] has got some work back, and what waits for it goes on. */
    fun goOn(now: Instant): DtlsStep {
        val current = phase as? Dtls12Phase.InClearText ?: return step(emptyList(), emptyList())
        val out = mutableListOf<ReadBuffer>()
        follow(current.candidates, current.candidates.goOn { at, said -> react(at, said, out, now) }, now)
        return step(out, emptyList())
    }

    /**
     * Whether [fragment] is of the one message the peer sends under its number. Anything else is left over from a handshake with other roles,
     * is an echo, or was damaged on the way, and must not use up the number.
     */
    private fun isExpected(fragment: HandshakeFragment): Boolean {
        val number = fragment.messageSeq
        val type = fragment.msgType
        return when (role) {
            DtlsRole.Server -> CLIENT_MESSAGES.getOrNull(number) == type
            // A HelloVerifyRequest comes before all of them, and then each has the next number.
            DtlsRole.Client ->
                SERVER_MESSAGES.getOrNull(number) == type ||
                    if (number == 0) type == HandshakeType.HelloVerifyRequest else SERVER_MESSAGES.getOrNull(number - 1) == type
        }
    }

    private fun parses(message: HandshakeMessage): Boolean {
        val body = message.body
        return when (message.msgType) {
            HandshakeType.ClientHello -> ClientHello.isWellFormed(body)
            HandshakeType.HelloVerifyRequest -> HelloVerifyRequest.parse(body)?.also { it.releaseViews() } != null
            HandshakeType.ServerHello -> ServerHello.isWellFormed(body)
            HandshakeType.Certificate -> CertificateMessage.parse(body)?.also { it.releaseViews() } != null
            HandshakeType.ServerKeyExchange -> ServerKeyExchange.parse(body)?.also { it.releaseViews() } != null
            HandshakeType.CertificateRequest -> CertificateRequest.isWellFormed(body)
            HandshakeType.ServerHelloDone -> body.remaining() == 0
            HandshakeType.ClientKeyExchange -> ClientKeyExchange.parse(body)?.also { it.releaseViews() } != null
            HandshakeType.CertificateVerify -> CertificateVerify.parse(body)?.also { it.releaseViews() } != null
            else -> false
        }
    }

    /** The one place that says which message each step takes. */
    private fun react(
        at: Candidate12,
        said: Said,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls12Step, Flight12> {
        val type = said.message.msgType
        return when (val step = at.step) {
            Dtls12Step.AwaitServerHello ->
                when (type) {
                    HandshakeType.HelloVerifyRequest -> onHelloVerifyRequest(at, said, out, now)
                    HandshakeType.ServerHello -> onServerHello(at, said)
                    else -> misfit()
                }
            else -> if (type == typeFor(step)) reactTo(at, step, said, out, now) else misfit()
        }
    }

    /** The same number can hold two types, because the numbers move by one behind a HelloVerifyRequest. */
    private fun typeFor(step: Dtls12Step): HandshakeType =
        when (step) {
            Dtls12Step.AwaitServerHello -> HandshakeType.ServerHello
            is Dtls12Step.AwaitServerCertificate, is Dtls12Step.AwaitClientCertificate -> HandshakeType.Certificate
            is Dtls12Step.AwaitServerKeyExchange -> HandshakeType.ServerKeyExchange
            is Dtls12Step.AwaitCertificateRequest -> HandshakeType.CertificateRequest
            is Dtls12Step.AwaitServerHelloDone -> HandshakeType.ServerHelloDone
            Dtls12Step.AwaitClientHello -> HandshakeType.ClientHello
            is Dtls12Step.AwaitClientKeyExchange -> HandshakeType.ClientKeyExchange
            is Dtls12Step.AwaitCertificateVerify -> HandshakeType.CertificateVerify
            is Dtls12Step.AwaitServerFinished -> HandshakeType.Finished
        }

    private fun reactTo(
        at: Candidate12,
        step: Dtls12Step,
        said: Said,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls12Step, Flight12> =
        when (step) {
            Dtls12Step.AwaitServerHello -> misfit() // two messages may come there ([react])
            is Dtls12Step.AwaitServerCertificate ->
                onCertificate(at, said) { Dtls12Step.AwaitServerKeyExchange(step.hellos.fork(factory), it) }
            is Dtls12Step.AwaitServerKeyExchange -> onServerKeyExchange(at, step, said)
            is Dtls12Step.AwaitCertificateRequest -> at.take(said, Dtls12Step.AwaitServerHelloDone(step.exchange.fork(factory)))
            is Dtls12Step.AwaitServerHelloDone -> onServerHelloDone(at, step.exchange, said, out, now)
            Dtls12Step.AwaitClientHello -> onClientHello(at, said, out, now)
            is Dtls12Step.AwaitClientCertificate ->
                onCertificate(at, said) { Dtls12Step.AwaitClientKeyExchange(step.hellos.fork(factory), it) }
            is Dtls12Step.AwaitClientKeyExchange -> onClientKeyExchange(at, step, said)
            is Dtls12Step.AwaitCertificateVerify -> onCertificateVerify(at, step, said)
            is Dtls12Step.AwaitServerFinished -> misfit() // not in clear text
        }

    /** Whatever came before it, this side cannot use the message. */
    private fun unusable(why: DtlsEnd.Failed = DtlsEnd.Failed.Peer.NotAgreed.NothingFits): Reaction<Dtls12Step, Flight12> =
        Reaction.Refused(why, RestsOn.TheMessage)

    /** It does not go with what came before. */
    private fun misfit(): Reaction<Dtls12Step, Flight12> =
        Reaction.Refused(DtlsEnd.Failed.Peer.NotAgreed.NothingFits, RestsOn.WhatCameBefore)

    /** [message] fits, and [step] is what comes then; the flight that is out stays the one to repeat. */
    private fun Candidate12.take(
        said: Said,
        step: Dtls12Step,
    ): Reaction<Dtls12Step, Flight12> =
        Reaction.Taken(Candidate(conversation.fork().also { it.heard(said.message) }, step, flight, Candidate.Origin.Took(said, this)))

    private inline fun onCertificate(
        at: Candidate12,
        said: Said,
        next: (ReceivedCertificate) -> Dtls12Step,
    ): Reaction<Dtls12Step, Flight12> {
        val list = CertificateMessage.parse(said.message.body) ?: return unusable()
        val received =
            try {
                val der = list.certificates.firstOrNull() ?: return unusable(DtlsEnd.Failed.Peer.Unverified.NoCertificate)
                if (!expected().admits(
                        SelfSignedCertificate.fingerprintOf(der, factory),
                    )
                ) {
                    return unusable(DtlsEnd.Failed.Peer.Unverified.OtherCertificate)
                }
                ReceivedCertificate.of(der, factory)
            } finally {
                list.releaseViews()
            }
        return when (received) {
            is Check.Passed -> at.take(said, next(received.value))
            Check.Refused -> unusable()
        }
    }

    // ── what comes protected ─────────────────────────────────────────────────────────────────────

    private enum class Opening { Done, NoKeysYet }

    private fun onSealedHandshake(
        record: DtlsRecord,
        source: Source,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Opening =
        when (val current = phase) {
            is Dtls12Phase.InClearText -> onFirstSealed(current.candidates, record, source, out, now)
            is Dtls12Phase.AwaitFinished -> {
                current.settled.opened(record, ContentType.Handshake) { onSealedMessages(it, out, now) }
                Opening.Done
            }
            is Dtls12Phase.Established -> {
                current.settled.opened(record, ContentType.Handshake) { content ->
                    withFragments(content) { if (it.msgType == HandshakeType.Finished) onMessageAfterTheEnd(current, it) }
                }
                Opening.Done
            }
            Dtls12Phase.NotStarted, is Dtls12Phase.Ended -> Opening.Done
        }

    /** The server's Finished covers all that was said, our signature too, so the candidate it fits is the way the handshake went. */
    private fun onFirstSealed(
        candidates: Candidates<Dtls12Step, Flight12>,
        record: DtlsRecord,
        source: Source,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Opening {
        var opening = Opening.NoKeysYet
        val ways =
            when (source) {
                Source.Wire -> candidates.all
                is Source.Held -> source.untried
            }
        for (candidate in ways) {
            val step = candidate.step as? Dtls12Step.AwaitServerFinished ?: continue
            val content = step.keys.protection.open(record, ContentType.Handshake) ?: continue
            opening = Opening.Done
            try {
                if (!isFinishedOf(candidate, step, content)) continue
                phase = Dtls12Phase.AwaitFinished(settle(candidates, candidate, step.keys), step.certificate)
                onSealedMessages(content, out, now)
                return Opening.Done
            } finally {
                content.freeIfNeeded()
            }
        }
        return opening
    }

    private fun isFinishedOf(
        candidate: Candidate12,
        step: Dtls12Step.AwaitServerFinished,
        content: ReadBuffer,
    ): Boolean {
        var fits = false
        withFragments(content) {
            if (it.msgType == HandshakeType.Finished && it.fragmentLength == it.length) {
                fits = confirmed(candidate.conversation, step.keys, step.certificate, it.fragmentBody) is Check.Passed
            }
        }
        return fits
    }

    /** Only Finished is missing, so nothing else is taken. */
    private fun onSealedMessages(
        content: ReadBuffer,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) = withFragments(content) { fragment ->
        val current = phase
        if (current is Dtls12Phase.AwaitFinished && fragment.msgType == HandshakeType.Finished) {
            current.settled.messages.offer(fragment) { message ->
                try {
                    timer.answered(now)
                    onFinished(current, message, out, now)
                } finally {
                    message.body.freeIfNeeded()
                }
            }
        }
    }

    /**
     * In DTLS 1.2 the server sends the last flight, so only it may have to send it again. A finished
     * peer that answered too would be answered in turn, for ever where the round trip exceeds the limit on it.
     */
    private fun onMessageAfterTheEnd(
        current: Dtls12Phase.Established,
        fragment: HandshakeFragment,
    ) {
        if (role == DtlsRole.Server && current.settled.messages.isRetransmission(fragment)) peerRetransmitAfterEstablished = true
    }

    /** [right] is the way the handshake went; everything of the others is given back. */
    private fun settle(
        candidates: Candidates<Dtls12Step, Flight12>,
        right: Candidate12,
        keys: SessionKeys,
    ): Settled12 {
        candidates.settleOn(right)
        releaseFlights(except = right.flight)
        return Settled12(right.conversation, keys, right.flight, factory)
    }

    private fun releaseFlights(except: Flight12) {
        for (flight in flights) if (flight !== except) flight.release()
        flights.retainAll { it === except }
    }

    private fun onFinished(
        current: Dtls12Phase.AwaitFinished,
        message: HandshakeMessage,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val settled = current.settled
        // Known since it came.
        if (!expected().admits(current.certificate.fingerprint)) return fail(DtlsEnd.Failed.Peer.Unverified.OtherCertificate)
        when (val peer = confirmed(settled.conversation, settled.keys, current.certificate, message.body)) {
            is Check.Passed -> {
                settled.conversation.heard(message)
                if (role == DtlsRole.Server) {
                    settled.flight = serverFinishFlight(settled, out, now)
                    releaseFlights(except = settled.flight)
                }
                establish(peer.value, settled)
            }
            Check.Refused -> fail(DtlsEnd.Failed.Peer.Unverified.NoProof)
        }
    }

    private fun confirmed(
        conversation: Conversation,
        keys: SessionKeys,
        certificate: ProvenCertificate,
        verifyData: ReadBuffer,
    ): Check<AuthenticatedPeer> {
        val peerLabel =
            when (role) {
                DtlsRole.Client -> Tls12KeySchedule.SERVER_FINISHED_LABEL
                DtlsRole.Server -> Tls12KeySchedule.CLIENT_FINISHED_LABEL
            }
        val expected = withTranscriptHash(conversation) { keySchedule.verifyData(keys.master, peerLabel, it) }
        return try {
            AuthenticatedPeer.confirm(certificate, expected, verifyData)
        } finally {
            expected.freeIfNeeded()
        }
    }

    // ── client role ──────────────────────────────────────────────────────────────────────────────

    /**
     * The server wants to see that we get what it sends to our address: our hello again, the same but for the cookie. The first hello and the
     * request are not part of what the handshake proves (RFC 6347 section 4.2.1), so what is heard begins anew.
     *
     * [Trials] counts the answers there are for a while. A request that says the same again gets none, and neither does one that comes for the
     * second hello or after the server has proven its first flight.
     */
    private fun onHelloVerifyRequest(
        at: Candidate12,
        said: Said,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls12Step, Flight12> {
        val sent = hello as? OurHello.Sent ?: return misfit()
        val request = HelloVerifyRequest.parse(said.message.body) ?: return misfit()
        return try {
            if (serverHasSpoken()) return misfit()
            if (!trials.takeCookieAnswer()) return Reaction.Waits
            val conversation = Conversation(TranscriptHash(factory), ownNumber = 1, peerNumber = 1)
            val again = plain(conversation, HandshakeType.ClientHello, ClientHello.withCookie(sent.body, request.cookie, factory))
            Reaction.Taken(
                Candidate(conversation, Dtls12Step.AwaitServerHello, emitFlight(listOf(again), out, now), Candidate.Origin.Took(said, at)),
            )
        } finally {
            request.releaseViews()
        }
    }

    private fun serverHasSpoken(): Boolean =
        (phase as? Dtls12Phase.InClearText)?.candidates?.all?.any { it.step is Dtls12Step.AwaitServerFinished } == true

    private fun onServerHello(
        at: Candidate12,
        said: Said,
    ): Reaction<Dtls12Step, Flight12> {
        val sh = ServerHello.parse(said.message.body) ?: return unusable()
        // Every field is a view over `said.message.body`; what survives this handler is copied.
        return try {
            // We offered DTLS 1.3. A server that speaks it and answers in 1.2 did not get that offer (RFC 8446 section 4.1.3).
            if (beginning is Beginning.HelloForBoth && carriesDowngradeSentinel(sh.random)) {
                return unusable(DtlsEnd.Failed.Peer.NotAgreed.Downgraded)
            }
            if (sh.cipherSuite != CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256) return unusable()
            if (sh.extensions.any { it.type !in offered }) return unusable() // RFC 5246 section 7.4.1.4
            if (!sh.extensions.nameExtendedMasterSecret()) return unusable()
            at.take(said, Dtls12Step.AwaitServerCertificate(Hellos(copyOf(sh.random, factory))))
        } finally {
            sh.releaseViews()
        }
    }

    /** RFC 7627 sections 5.2 and 5.3: without it the master secret is not bound to this handshake, and there is none. */
    private fun List<Extension>.nameExtendedMasterSecret(): Boolean = any { it.type == ExtensionType.ExtendedMasterSecret }

    /** The signature over the key exchange is what proves the server's certificate in DTLS 1.2 (RFC 8422 §5.4). */
    private fun onServerKeyExchange(
        at: Candidate12,
        step: Dtls12Step.AwaitServerKeyExchange,
        said: Said,
    ): Reaction<Dtls12Step, Flight12> {
        val ske = ServerKeyExchange.parse(said.message.body) ?: return misfit()
        try {
            if (ske.curve !in groups) return unusable()
            if (!trials.takeOperations(1)) return Reaction.OutOfWork // verify
            val signed = signedParamsBytes(ske, step.hellos.peerRandom)
            val proven =
                try {
                    ProvenCertificate.verify(step.certificate, signed, ske.signatureScheme, ske.signature, factory)
                } finally {
                    signed.freeIfNeeded()
                }
            if (!expected().admits(step.certificate.fingerprint)) return misfit() // known since it came
            return when (proven) {
                is Check.Passed -> {
                    val exchange = ServerExchange(step.hellos.fork(factory), proven.value, ske.curve, copyOf(ske.publicPoint, factory))
                    at.take(said, Dtls12Step.AwaitCertificateRequest(exchange))
                }
                Check.Refused -> misfit()
            }
        } finally {
            ske.releaseViews()
        }
    }

    /** The server has said all it says in clear text; we answer with our flight, which ends in our Finished. */
    private fun onServerHelloDone(
        at: Candidate12,
        exchange: ServerExchange,
        said: Said,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls12Step, Flight12> {
        if (!trials.takeOperations(3)) return Reaction.OutOfWork // a pair, agree, sign
        val pair = pair(exchange.group)
        val premaster =
            when (val agreed = pair.agree(exchange.serverPoint)) {
                is Check.Passed -> agreed.value
                Check.Refused -> return misfit()
            }
        val conversation = at.conversation.fork().also { it.heard(said.message) }
        val items = mutableListOf<FlightItem12>()
        // Certificate (our own — WebRTC mutual auth), then ClientKeyExchange.
        items +=
            plain(conversation, HandshakeType.Certificate, buildBody { CertificateMessage(listOf(certificate.derEncoded)).bodyInto(it) })
        items += plain(conversation, HandshakeType.ClientKeyExchange, buildBody { ClientKeyExchange(pair.localPublicPoint).bodyInto(it) })
        // Derive keys now that both points are known — session_hash (RFC 7627) is the transcript through
        // ClientKeyExchange, so this MUST run before CertificateVerify is appended.
        val keys = deriveKeys(conversation, exchange.hellos.fork(factory), premaster)
        // CertificateVerify proves we own the cert whose fingerprint is in our SDP — sign the transcript
        // so far (ClientHello … ClientKeyExchange) with our identity key.
        items += certificateVerify(conversation)
        // ChangeCipherSpec then the encrypted Finished.
        items += FlightItem12.Plain(ContentType.ChangeCipherSpec, singleByte(1))
        items += buildFinished(conversation, Tls12KeySchedule.CLIENT_FINISHED_LABEL, keys)
        val step = Dtls12Step.AwaitServerFinished(keys, exchange.certificate)
        val next = Candidate12(conversation, step, emitFlight(items, out, now), Candidate.Origin.Took(said, at))
        newlyKeyed += next
        return Reaction.Taken(next)
    }

    /** What we signed, and the CertificateVerify with it. */
    private class Signed(
        val transcript: ReadBuffer,
        val body: ReadBuffer,
    )

    private val signed = ArrayList<Signed>()

    /**
     * One signature for one transcript. Two are never alike, and the peer's Finished covers the one it got: a way that was given up and comes again has
     * to say what it said before.
     */
    private fun certificateVerify(conversation: Conversation): FlightItem12 {
        val transcript = conversation.transcript.currentSha256()
        val known = signed.firstOrNull { it.transcript.contentEquals(transcript) }
        if (known != null) {
            transcript.freeIfNeeded()
        } else {
            signed += Signed(transcript, signCertificateVerify(conversation))
        }
        return plain(conversation, HandshakeType.CertificateVerify, copyOf((known ?: signed.last()).body, factory))
    }

    private fun signCertificateVerify(conversation: Conversation): ReadBuffer {
        val message = conversation.transcript.currentBytes()
        val raw = blockingSignatures().ops.signBlocking(certificate.signingKey, message)
        val derSig = if (ecdsaSignatureEncoding == EcdsaSignatureEncoding.Der) raw else ecdsaSignatureToDer(SignatureScheme.EcdsaP256, raw)
        val body = buildBody { CertificateVerify(SignatureSchemeId.EcdsaSecp256r1Sha256, derSig).bodyInto(it) }
        // All three are scratch for this one signature, and `derSig === raw` on a platform whose native
        // encoding is already DER — freeing it twice would be a double release, hence the identity check.
        message.freeIfNeeded()
        if (derSig !== raw) raw.freeIfNeeded()
        derSig.freeIfNeeded()
        return body
    }

    // ── server role ──────────────────────────────────────────────────────────────────────────────

    private fun onClientHello(
        at: Candidate12,
        said: Said,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls12Step, Flight12> {
        val ch = ClientHello.parse(said.message.body) ?: return misfit()
        return try {
            if (CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256 !in ch.cipherSuites) return unusable()
            if (!ch.extensions.nameExtendedMasterSecret()) return unusable()
            if (!trials.takeOperations(2)) return Reaction.OutOfWork // a pair, sign
            val hellos = Hellos(copyOf(ch.random, factory))
            val conversation = at.conversation.fork().also { it.heard(said.message) }
            val flight = serverHelloFlight(conversation, ch, hellos, out, now)
            Reaction.Taken(
                Candidate(conversation, Dtls12Step.AwaitClientCertificate(hellos), flight, Candidate.Origin.Took(said, at)),
            )
        } finally {
            ch.releaseViews()
        }
    }

    private fun onClientKeyExchange(
        at: Candidate12,
        step: Dtls12Step.AwaitClientKeyExchange,
        said: Said,
    ): Reaction<Dtls12Step, Flight12> {
        val cke = ClientKeyExchange.parse(said.message.body) ?: return misfit()
        if (!trials.takeOperations(1)) return Reaction.OutOfWork // agree
        val premaster =
            try {
                pair(NamedGroup.Secp256r1).agree(cke.publicPoint)
            } finally {
                cke.releaseViews()
            }
        return when (premaster) {
            is Check.Passed -> {
                val conversation = at.conversation.fork().also { it.heard(said.message) }
                val keys = deriveKeys(conversation, step.hellos.fork(factory), premaster.value)
                val next = Dtls12Step.AwaitCertificateVerify(keys, step.certificate)
                Reaction.Taken(Candidate(conversation, next, at.flight, Candidate.Origin.Took(said, at)))
            }
            Check.Refused -> misfit()
        }
    }

    /** The client's proof that it owns its certificate: a signature over the handshake up to here (RFC 5246 §7.4.8). */
    private fun onCertificateVerify(
        at: Candidate12,
        step: Dtls12Step.AwaitCertificateVerify,
        said: Said,
    ): Reaction<Dtls12Step, Flight12> {
        if (!expected().admits(step.certificate.fingerprint)) return misfit() // known since it came
        if (!trials.takeOperations(1)) return Reaction.OutOfWork // verify
        val cv = CertificateVerify.parse(said.message.body) ?: return misfit()
        val signed = at.conversation.transcript.currentBytes()
        val proven =
            try {
                ProvenCertificate.verify(step.certificate, signed, cv.signatureScheme, cv.signature, factory)
            } finally {
                signed.freeIfNeeded()
                cv.releaseViews()
            }
        return when (proven) {
            is Check.Passed -> {
                at.conversation.heard(said.message)
                Reaction.Proves(proven.value, step.keys)
            }
            Check.Refused -> misfit()
        }
    }

    private fun serverHelloFlight(
        conversation: Conversation,
        ch: ClientHello,
        hellos: Hellos,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight12 {
        val flight = mutableListOf<FlightItem12>()
        val extensions = mutableListOf(Extension(ExtensionType.ExtendedMasterSecret, empty()))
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
        flight += plain(conversation, HandshakeType.ServerHello, sh)

        val certMsg = buildBody { CertificateMessage(listOf(certificate.derEncoded)).bodyInto(it) }
        flight += plain(conversation, HandshakeType.Certificate, certMsg)

        val skeMessage = serverKeyExchange(hellos)
        val ske = buildBody { skeMessage.bodyInto(it) }
        // `serverKeyExchange` builds both of these itself (a copy of our point, a fresh signature) and
        // `bodyInto` copies them into `ske` — so despite the name, this is the *built* case of
        // [ServerKeyExchange.releaseViews], not the decoded one, and the buffers really are ours.
        skeMessage.releaseViews()
        flight += plain(conversation, HandshakeType.ServerKeyExchange, ske)

        // CertificateRequest — WebRTC mutual auth (RFC 8827): ask the client for its certificate.
        flight += plain(conversation, HandshakeType.CertificateRequest, certificateRequestBody())

        flight += plain(conversation, HandshakeType.ServerHelloDone, empty())
        return emitFlight(flight, out, now)
    }

    private fun serverFinishFlight(
        settled: Settled12,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight12 =
        emitFlight(
            listOf(
                FlightItem12.Plain(ContentType.ChangeCipherSpec, singleByte(1)),
                buildFinished(settled.conversation, Tls12KeySchedule.SERVER_FINISHED_LABEL, settled.keys),
            ),
            out,
            now,
        )

    private fun serverKeyExchange(hellos: Hellos): ServerKeyExchange {
        val point = copyOf(pair(NamedGroup.Secp256r1).localPublicPoint, factory)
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

    /** Consumes [hellos] and [premaster]; the transcript has to end with the ClientKeyExchange, which the session hash covers. */
    private fun deriveKeys(
        conversation: Conversation,
        hellos: Hellos,
        premaster: PlatformBuffer,
    ): SessionKeys {
        val clientRandom = clientRandom(hellos)
        val serverRandom = serverRandom(hellos)
        val sessionHash = conversation.transcript.currentSha256()
        val master =
            try {
                keySchedule.masterSecret(premaster, sessionHash)
            } finally {
                premaster.freeNativeMemory()
                // The session hash is a one-shot input to the extended-master-secret PRF (RFC 7627).
                sessionHash.freeIfNeeded()
            }
        val keyBlock = keySchedule.keyBlock(master, serverRandom, clientRandom, Dtls12RecordProtection.KEY_BLOCK_BYTES)
        // `fromKeyBlock` copies out of the block, so it is spent as soon as it has been split.
        val protection = Dtls12RecordProtection.fromKeyBlock(keyBlock, client = role == DtlsRole.Client, factory)
        keyBlock.freeIfNeeded()
        return SessionKeys(hellos, master, protection)
    }

    private fun buildFinished(
        conversation: Conversation,
        label: String,
        keys: SessionKeys,
    ): FlightItem12 =
        withTranscriptHash(conversation) { hash ->
            FlightItem12.Protected(
                framed(conversation, HandshakeType.Finished, keySchedule.verifyData(keys.master, label, hash)),
                keys.protection,
            )
        }

    /**
     * Run [block] with the transcript hash at this instant, releasing it afterwards. Every use of the
     * running hash is a one-shot input to a signature, a MAC or a key derivation — none of them retain it.
     */
    private inline fun <T> withTranscriptHash(
        conversation: Conversation,
        block: (ReadBuffer) -> T,
    ): T {
        val hash = conversation.transcript.currentSha256()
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

    private fun clientHelloFlight(
        conversation: Conversation,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight12 {
        val extensions = listOf(supportedGroupsExtension(), signatureAlgorithmsExtension()) + HelloForDtls12(factory).extensions()
        val legacySessionId = empty()
        val legacyCookie = empty() // no cookie on the initial hello
        val ch =
            buildBody {
                ClientHello(
                    ProtocolVersion.Dtls12,
                    localRandom,
                    legacySessionId,
                    legacyCookie,
                    listOf(HelloForDtls12.CIPHER_SUITE),
                    extensions,
                ).bodyInto(it)
            }
        // Every part of the hello is copied into `ch` by `bodyInto`, so this is their last reader.
        // `localRandom` is NOT here: it is retained for the key schedule and freed in [close].
        legacySessionId.freeIfNeeded()
        legacyCookie.freeIfNeeded()
        for (extension in extensions) extension.body.freeIfNeeded()
        hello = OurHello.Sent(copyOf(ch, factory))
        return emitFlight(listOf(plain(conversation, HandshakeType.ClientHello, ch)), out, now)
    }

    /** The flight of a [body] that somebody else has sent; from here on it is ours to repeat. */
    private fun sentAlready(
        conversation: Conversation,
        body: ReadBuffer,
        now: Instant,
    ): Flight12 {
        hello = OurHello.Sent(copyOf(body, factory))
        val item = plain(conversation, HandshakeType.ClientHello, copyOf(body, factory))
        timer.sent(now)
        return Flight12(listOf(item)).also { flights += it }
    }

    /** Frame [body] as one handshake message, hash it into the transcript, and return its wire form. **Consumes [body].** */
    private fun framed(
        conversation: Conversation,
        msgType: HandshakeType,
        body: ReadBuffer,
    ): ReadBuffer {
        val message = HandshakeMessage(msgType, conversation.ownNumber++, body)
        conversation.transcript.append(message)
        val wire = factory.allocate(message.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        message.encodeInto(wire)
        wire.resetForRead()
        body.freeIfNeeded()
        return wire
    }

    private fun plain(
        conversation: Conversation,
        msgType: HandshakeType,
        body: ReadBuffer,
    ): FlightItem12 = FlightItem12.Plain(ContentType.Handshake, framed(conversation, msgType, body))

    private fun emitFlight(
        items: List<FlightItem12>,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight12 {
        for (item in items) out += emit(item)
        timer.sent(now)
        return Flight12(items).also { flights += it }
    }

    private fun emit(item: FlightItem12): ReadBuffer =
        when (item) {
            is FlightItem12.Plain -> encode(DtlsRecord(item.contentType, ProtocolVersion.Dtls12, EPOCH_0, numbers.take(), item.payload))
            is FlightItem12.Protected -> {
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

    private fun Dtls12RecordProtection.open(
        record: DtlsRecord,
        type: ContentType,
    ): ReadBuffer? = open(record.fragment, record.epoch, record.sequenceNumber, type.value, DTLS12)

    /** Gives [use] what [record] says, if it opens. */
    private inline fun Settled12.opened(
        record: DtlsRecord,
        type: ContentType,
        use: (ReadBuffer) -> Unit,
    ) {
        // The AEAD's OWN output buffer, this method's to free. Undecryptable: dropped (RFC 6347).
        val content = keys.protection.open(record, type) ?: return
        try {
            use(content)
        } finally {
            content.freeIfNeeded()
        }
    }

    /** Nothing is opened as application data before the peer is authenticated. */
    private fun openApplicationData(record: DtlsRecord): ReadBuffer? {
        if (record.epoch != EPOCH_1) return null
        return (phase as? Dtls12Phase.Established)
            ?.settled
            ?.keys
            ?.protection
            ?.open(record, ContentType.ApplicationData)
    }

    /** Only an alert that decrypts under keys of this handshake is the peer's; any other is dropped (RFC 6347 section 4.1.2.7). */
    private fun onAlert(record: DtlsRecord) {
        if (record.epoch != EPOCH_1) return
        for (keys in keysInUse()) {
            val content = keys.protection.open(record, ContentType.Alert) ?: continue
            val alert =
                try {
                    TlsAlert.parse(content, ProtocolVersion.Dtls12)
                } finally {
                    content.freeIfNeeded()
                }
            return when (alert) {
                TlsAlert.CloseNotify -> end(DtlsEnd.Closed)
                is TlsAlert.Fatal ->
                    fail(if (phase is Dtls12Phase.Established) BrokeOff.Later(alert.code) else BrokeOff.InTheHandshake(alert.code))
                TlsAlert.Ignorable -> Unit
            }
        }
    }

    private fun keysInUse(): List<SessionKeys> =
        when (val p = phase) {
            is Dtls12Phase.InClearText ->
                p.candidates.all.mapNotNull {
                    when (val step = it.step) {
                        is Dtls12Step.AwaitServerFinished -> step.keys
                        else -> null
                    }
                }
            is Dtls12Phase.AwaitFinished -> listOf(p.settled.keys)
            is Dtls12Phase.Established -> listOf(p.settled.keys)
            Dtls12Phase.NotStarted, is Dtls12Phase.Ended -> emptyList()
        }

    // ── terminal transitions ─────────────────────────────────────────────────────────────────────

    private fun establish(
        peer: AuthenticatedPeer,
        settled: Settled12,
    ) {
        timer.stop()
        forgetWhatWasSaid(settled)
        phase = Dtls12Phase.Established(settled, DtlsState.Established(peer.fingerprint, DtlsVersion.Dtls12))
    }

    /** All that is needed of what was said is the server's last flight, which the client may ask for again. */
    private fun forgetWhatWasSaid(settled: Settled12) {
        settled.conversation.close()
        if (role == DtlsRole.Client) {
            settled.flight = SILENCE
            releaseFlights(except = SILENCE)
        }
        forgetSigned()
        forgetHello()
    }

    private fun forgetHello() {
        (hello as? OurHello.Sent)?.body?.freeIfNeeded()
        hello = OurHello.None
    }

    private fun forgetSigned() {
        for (s in signed) {
            s.transcript.freeIfNeeded()
            s.body.freeIfNeeded()
        }
        signed.clear()
    }

    private fun fail(reason: DtlsEnd.Failed) = end(reason)

    /** Terminal: the keys go now, so nothing after this can use them. */
    private fun end(state: DtlsState) {
        timer.stop()
        val last = phase
        phase = Dtls12Phase.Ended(state)
        held.close()
        when (last) {
            is Dtls12Phase.InClearText -> last.candidates.close()
            is Dtls12Phase.AwaitFinished -> last.settled.release()
            is Dtls12Phase.Established -> last.settled.release()
            Dtls12Phase.NotStarted, is Dtls12Phase.Ended -> Unit
        }
        releaseFlights(except = SILENCE)
        forgetSigned()
    }

    private fun stateNow(): DtlsState =
        when (val p = phase) {
            is Dtls12Phase.Established -> p.state
            is Dtls12Phase.Ended -> p.state
            Dtls12Phase.NotStarted, is Dtls12Phase.InClearText, is Dtls12Phase.AwaitFinished -> DtlsState.Handshaking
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
            if (id in HelloForDtls12.SRTP_PROFILES) return SrtpProtectionProfile(id)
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
        val SILENCE = Flight12(emptyList())

        /** What each side says in clear text; the place in the list is the message number. */
        val SERVER_MESSAGES =
            listOf(
                HandshakeType.ServerHello,
                HandshakeType.Certificate,
                HandshakeType.ServerKeyExchange,
                HandshakeType.CertificateRequest,
                HandshakeType.ServerHelloDone,
            )
        val CLIENT_MESSAGES =
            listOf(
                HandshakeType.ClientHello,
                HandshakeType.Certificate,
                HandshakeType.ClientKeyExchange,
                HandshakeType.CertificateVerify,
            )

        const val RANDOM_BYTES = 32

        const val EPOCH_0 = 0
        const val EPOCH_1 = 1
        const val DTLS12 = 0xFEFD
        const val RENEGOTIATION_SCSV = 0x00FF // TLS_EMPTY_RENEGOTIATION_INFO_SCSV (RFC 5746 §3.3)
        const val MAX_MESSAGE_BYTES = 4096

        // "DOWNGRD\x01" — the RFC 8446 §4.1.3 sentinel a 1.3-capable server stamps into its ServerHello
        // Random when negotiating DTLS 1.2 (List, not a primitive array — directive #1).
        val DOWNGRADE_SENTINEL: List<Int> = listOf(0x44, 0x4F, 0x57, 0x4E, 0x47, 0x52, 0x44, 0x01)
    }
}

private typealias Candidate12 = Candidate<Dtls12Step, Flight12>

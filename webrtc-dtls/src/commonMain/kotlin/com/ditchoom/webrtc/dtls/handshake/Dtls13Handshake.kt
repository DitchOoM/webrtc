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
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.DtlsVersion
import com.ditchoom.webrtc.dtls.ExpectedPeer
import com.ditchoom.webrtc.dtls.KeyExchangeGroup
import com.ditchoom.webrtc.dtls.crypto.Dtls13RecordProtection
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange
import com.ditchoom.webrtc.dtls.crypto.KeyAgreements
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.crypto.Tls13KeySchedule
import com.ditchoom.webrtc.dtls.wire.Arrival
import com.ditchoom.webrtc.dtls.wire.CertificateVerify
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.HeldRecords
import com.ditchoom.webrtc.dtls.wire.NamedGroup
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.Said
import com.ditchoom.webrtc.dtls.wire.ServerHello
import com.ditchoom.webrtc.dtls.wire.SignatureSchemeId
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.TlsAlert
import com.ditchoom.webrtc.dtls.wire.copyOf
import com.ditchoom.webrtc.dtls.wire.releaseDecodedViews
import com.ditchoom.webrtc.dtls.wire.sliceOf
import com.ditchoom.webrtc.dtls.wire.u16
import com.ditchoom.webrtc.dtls.wire.u48
import com.ditchoom.webrtc.dtls.wire.u8
import kotlin.time.Duration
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
    private val trials: Trials = Trials(),
    private val numbers: ClearTextNumbers = ClearTextNumbers(),
    private val rounds: Rounds = Rounds.CountedHere,
    private val agreements: KeyAgreements = KeyAgreements.OfThisRuntime,
    private val expected: () -> ExpectedPeer = { ExpectedPeer.NotKnownYet },
) : DtlsHandshakeFsm {
    private val factory: BufferFactory = config.bufferFactory
    private val random = config.random
    private val schedule = Tls13KeySchedule(factory)

    /** Protected records that overtook the hello their keys come from. */
    private val held = HeldRecords(factory)

    // The groups this RUNTIME can actually do, in our preference order. Curve support is a runtime
    // property rather than a platform one — see [EcdheKeyExchange.isAvailable] for the Android case that
    // made that concrete — so every decision below (what we advertise, what we key-share, what we accept,
    // what we ask a peer to retry with) is taken over this list and never over the full enum.
    private val availableGroups: List<KeyExchangeGroup> =
        KeyExchangeGroup.entries.filter { EcdheKeyExchange.isAvailable(it.agreementCurve, agreements) }

    // Our effective preference: the configured group when this runtime can do it, else the best one it
    // can. `config.keyExchangeGroup` stays the *request*; this is what we can honour. Empty means no
    // group at all, which every use site below turns into [DtlsEnd.Failed.Here.NoKeyAgreement] rather than a throw.
    private val preferredGroup: KeyExchangeGroup? =
        config.keyExchangeGroup.takeIf { it in availableGroups } ?: availableGroups.firstOrNull()

    private var phase: Dtls13Phase = Dtls13Phase.NotStarted

    /** What we said first, for a server that answers it in DTLS 1.2. */
    var hello: OurHello = OurHello.None
        private set
    private val localRandom: ReadBuffer = randomBytes(RANDOM_BYTES)

    // Record send state: monotonic per epoch, one count for all candidates. Epoch 0 = plaintext, 2 = handshake keys, 3 = app keys.
    private var epoch2Seq = 0L
    private var epoch3Seq = 0L

    private var closed = false

    /** Every flight that may be sent again (RFC 9147 §5.8). */
    private val flights = ArrayList<Flight13>()
    private val timer = RetransmitTimer()

    // Set within one onDatagram when, AFTER we reached Established, a handshake record arrives that the peer
    // has sent before — meaning the peer is still handshaking and retransmitting its flight, i.e. our final flight
    // was lost. RFC 6347 §4.2.4 / RFC 9147 §5.8.1: we must retain our last flight and retransmit it in
    // response, or a single lost final flight deadlocks (we sit Established, the peer retransmits forever
    // and times out). onDatagram sends it again when this is set.
    private var peerRetransmitAfterEstablished = false

    // The clock instant of our most recent post-Established last-flight retransmit. We rate-limit that
    // response (below) to at most once per the timer's initial interval so two peers that BOTH finished cannot echo
    // each other's re-sent flights forever: if our final flight was truly lost the peer retransmits on its
    // own timer (spaced ≥ the timer's initial interval) and each retransmit still draws a response, but the peer's
    // immediate echo of OUR re-send (arriving within the interval — sub-RTT ≪ 1 s) is suppressed, so the
    // mutual handshake-record storm dies after one exchange instead of saturating the transport and
    // starving the SCTP handshake that rides above it (the impaired-lane stall the DTLS+SCTP repro caught).
    private var lastEstablishedResendAt: Instant? = null

    // ── sans-io surface ──────────────────────────────────────────────────────────────────────────

    override fun start(now: Instant): DtlsStep {
        check(phase == Dtls13Phase.NotStarted) { "start() called twice" }
        val out = mutableListOf<ReadBuffer>()
        val conversation = Conversation(TranscriptHash(factory, dtls13 = true))
        when (role) {
            DtlsRole.Client ->
                // A runtime without any usable group is a typed terminal, not a throw.
                when (val offer = keyOffer(preferredGroup)) {
                    is Check.Passed -> {
                        val flight = clientHelloFlight(conversation, offer.value, Cookie.None, out, now)
                        begin(conversation, Dtls13Step.AwaitServerHello(offer.value, RetryAllowance.OneLeft), flight)
                    }
                    Check.Refused -> {
                        conversation.close()
                        fail(DtlsEnd.Failed.Here.NoKeyAgreement)
                    }
                }
            DtlsRole.Server -> begin(conversation, Dtls13Step.AwaitClientHello, SILENCE)
        }
        return step(out, emptyList())
    }

    private fun begin(
        conversation: Conversation,
        step: Dtls13Step,
        flight: Flight13,
    ) {
        val first = Candidate13(conversation, step, flight, Candidate.Origin.Beginning)
        phase =
            Dtls13Phase.InClearText(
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
    }

    private fun keyOffer(group: KeyExchangeGroup?): Check<KeyOffer> {
        val usable = group ?: return Check.Refused
        val ecdhe = EcdheKeyExchange.generateOrNull(usable.agreementCurve, agreements) ?: return Check.Refused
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
        walkRecords(datagram, out, appData, now, Source.Wire)
        while (newlyKeyed.isNotEmpty()) {
            val source = Source.Held(newlyKeyed.toList())
            newlyKeyed.clear()
            held.retry { walkRecords(it, out, appData, now, source) }
        }
        if (phase !is Dtls13Phase.InClearText) held.close() // no other keys will come
        // The peer retransmitted its handshake flight after we finished → our final flight was lost.
        // Retransmit it (RFC 6347 §4.2.4 / RFC 9147 §5.8.1) so the peer can complete, instead of sitting
        // Established while it retransmits into the void until its handshake budget expires. The handshake
        // keys outlive the handshake (see Dtls13Phase.Established), so re-emitting our epoch-2 flight is
        // sound; each retransmit gets fresh record sequence numbers via emit().
        val established = phase as? Dtls13Phase.Established
        if (peerRetransmitAfterEstablished && established != null) {
            val last = lastEstablishedResendAt
            if (last == null || now - last >= timer.initial) {
                for (item in established.settled.flight.items) out += emit(item)
                lastEstablishedResendAt = now
            }
        }
        // Keep our retransmit timer armed while we are still handshaking with an unacked flight. Every
        // whole message stops the timer, so receiving a PARTIAL peer flight (e.g. their
        // Certificate but not yet their Finished — the Finished was lost) leaves us with progress but NO
        // armed timer, and we stop retransmitting our own flight. Without this re-arm a lost final message
        // deadlocks both sides: we go silent, the peer waits. Reset the backoff to the initial interval —
        // receiving new handshake bytes is genuine progress, so retry promptly rather than at a grown delay.
        if (toRepeat().isNotEmpty() && timer.deadline == null) timer.restart(now)
        return step(out, appData)
    }

    /** The ways that have keys no held record was tried with. */
    private val newlyKeyed = ArrayList<Candidate13>()

    private sealed interface Source {
        data object Wire : Source

        /** Held already, and tried with every key but those of [untried]. */
        class Held(
            val untried: List<Candidate13>,
        ) : Source
    }

    override fun onTimeout(now: Instant): DtlsStep {
        val deadline = timer.deadline ?: return step(emptyList(), emptyList())
        val items = toRepeat()
        if (items.isEmpty() || now < deadline) return step(emptyList(), emptyList())
        val out = items.map { emit(it) }
        timer.repeated(now)
        if (rounds == Rounds.CountedHere) trials.timerFired()
        return step(out, emptyList())
    }

    /** What the timer is for: nothing once the handshake is over. */
    private fun toRepeat(): List<FlightItem13> =
        when (val p = phase) {
            is Dtls13Phase.InClearText -> p.candidates.toRepeat(timer.repetitions).flatMap { it.items }
            Dtls13Phase.NotStarted, is Dtls13Phase.Established, is Dtls13Phase.Ended -> emptyList()
            is Dtls13Phase.Protected -> (if (timer.repetitions == 0) listOf(p.settled.flight) else p.settled.flights).flatMap { it.items }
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
        if (phase is Dtls13Phase.Ended) return step(emptyList(), emptyList())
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
        end(DtlsEnd.Closed)
        return step(out, emptyList())
    }

    override fun nextDeadline(now: Instant): Instant? = if (toRepeat().isEmpty()) null else timer.deadline

    override val standing: DtlsHandshakeFsm.Standing
        get() =
            when (val p = phase) {
                Dtls13Phase.NotStarted -> DtlsHandshakeFsm.Standing.Unproven(Refusal.None)
                is Dtls13Phase.InClearText -> DtlsHandshakeFsm.Standing.Unproven(p.candidates.lastRefusal)
                is Dtls13Phase.Established -> DtlsHandshakeFsm.Standing.Proven
                is Dtls13Phase.Protected -> DtlsHandshakeFsm.Standing.Unproven(Refusal.None)
                is Dtls13Phase.Ended -> DtlsHandshakeFsm.Standing.Over
            }

    /**
     * Release everything this FSM holds — key material, retained handshake artifacts, the transcript, the
     * partial messages, and the flights kept for retransmission. Idempotent.
     */
    override fun close() {
        if (closed) return
        closed = true
        end(DtlsEnd.Closed)
        forgetHello()
        localRandom.freeIfNeeded()
        schedule.close()
    }

    // ── inbound record demux (mixed plaintext epoch-0 + unified-header epoch-2/3 in one datagram) ──

    /** Whether every record in [datagram] was used, or dropped. */
    private fun walkRecords(
        datagram: ReadBuffer,
        out: MutableList<ReadBuffer>,
        appData: MutableList<ReadBuffer>,
        now: Instant,
        source: Source,
    ): Boolean {
        var used = true
        val start = datagram.position()
        val end = datagram.limit()
        var pos = start
        while (pos < end) {
            val firstByte = datagram.u8(pos)
            if (Dtls13RecordProtection.isUnifiedHeader(firstByte)) {
                if (!Dtls13RecordProtection.isSupportedHeader(firstByte)) return used // a header form we cannot frame
                if (pos + Dtls13RecordProtection.HEADER_BYTES > end) return used // truncated header — drop tail
                val len = datagram.u16(pos + 3)
                val recordEnd = pos + Dtls13RecordProtection.HEADER_BYTES + len
                if (recordEnd > end) return used
                if (openProtected(datagram, pos, recordEnd, firstByte and 0x3, source, out, appData, now) == Opening.NoKeysYet) {
                    used = false
                    if (source == Source.Wire) held.hold(datagram, pos, recordEnd)
                }
                pos = recordEnd
            } else {
                if (pos + DtlsRecord.HEADER_BYTES > end) return used
                val bodyStart = pos + DtlsRecord.HEADER_BYTES
                val bodyEnd = bodyStart + datagram.u16(pos + DTLS_LENGTH_OFFSET)
                if (bodyEnd > end) return used
                // The only clear text DTLS 1.3 has are the hellos. An alert or an ACK nobody authenticated is dropped.
                if (firstByte == ContentType.Handshake.value && datagram.u16(pos + DTLS_EPOCH_OFFSET) == EPOCH_0) {
                    // A slice of the received datagram — a REFERENCE on a pooled one, so it is released
                    // here rather than dropped. Every plaintext record in every ClientHello datagram.
                    val body = datagram.sliceOf(bodyStart, bodyEnd)
                    try {
                        val arrival = Arrival(datagram.u48(pos + DTLS_SEQUENCE_OFFSET), now, trials.rounds)
                        withFragments(body) { onClearText(it, arrival, out, now) }
                    } finally {
                        body.freeIfNeeded()
                    }
                }
                pos = bodyEnd
            }
            if (phase is Dtls13Phase.Ended) return used
        }
        return used
    }

    private enum class Opening { Done, NoKeysYet }

    private fun openProtected(
        datagram: ReadBuffer,
        start: Int,
        end: Int,
        epochBits: Int,
        source: Source,
        out: MutableList<ReadBuffer>,
        appData: MutableList<ReadBuffer>,
        now: Instant,
    ): Opening {
        val current = phase
        when (epochBits) {
            EPOCH_HANDSHAKE ->
                when (current) {
                    is Dtls13Phase.InClearText -> return onFirstProtected(current.candidates, datagram, start, end, source, out, now)
                    is Dtls13Phase.Protected ->
                        current.settled.keys.protection
                            .open(datagram, start, end)
                            ?.let { onHandshakeEpoch(it, out, now) }
                    Dtls13Phase.NotStarted, is Dtls13Phase.Ended -> Unit
                }
            // A server has these keys before the client is authenticated, but nothing is opened with them until it is.
            EPOCH_APP ->
                (current as? Dtls13Phase.Established)
                    ?.application
                    ?.protection
                    ?.open(datagram, start, end)
                    ?.let { onApplicationEpoch(it, appData) }
            else -> Unit
        }
        return Opening.Done
    }

    /** The keys cover the hellos as each side saw them, so the candidate whose keys open a record of the peer is the way they went. */
    private fun onFirstProtected(
        candidates: Candidates<Dtls13Step, Flight13>,
        datagram: ReadBuffer,
        start: Int,
        end: Int,
        source: Source,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Opening {
        val ways =
            when (source) {
                Source.Wire -> candidates.all
                is Source.Held -> source.untried
            }
        for (candidate in ways) {
            val step = candidate.step as? Dtls13Step.Keyed ?: continue
            val opened = step.keys.protection.open(datagram, start, end) ?: continue
            timer.answered(now)
            candidates.settleOn(candidate)
            val said = candidate.flights()
            releaseFlights(except = said)
            val settled = Settled13(candidate.conversation, step.keys, said, factory)
            phase =
                when (step) {
                    is Dtls13Step.AwaitServerFlight -> Dtls13Phase.AwaitEncryptedExtensions(settled)
                    is Dtls13Step.AwaitClientFlight ->
                        Dtls13Phase.AuthenticatingClient(settled, step.application, PeerProof.AwaitCertificate)
                }
            onHandshakeEpoch(opened, out, now)
            return Opening.Done
        }
        return Opening.NoKeysYet
    }

    private fun releaseFlights(except: List<Flight13>) {
        for (flight in flights) if (flight !in except) flight.release()
        flights.retainAll(except.toSet())
    }

    // `opened.content` is the AEAD's own output buffer, narrowed in place — not a slice — so every branch owes it a
    // release except the one that hands it to the driver.

    private fun onHandshakeEpoch(
        opened: Dtls13RecordProtection.Opened,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        try {
            when (opened.contentType) {
                ContentType.Handshake.value -> withFragments(opened.content) { onProtected(it, out, now) }
                ContentType.Alert.value -> if (phase !is Dtls13Phase.Established) onAlert(opened.content)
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
        when (val alert = TlsAlert.parse(content, ProtocolVersion.Dtls13)) {
            TlsAlert.CloseNotify -> end(DtlsEnd.Closed)
            is TlsAlert.Fatal ->
                fail(if (phase is Dtls13Phase.Established) BrokeOff.Later(alert.code) else BrokeOff.InTheHandshake(alert.code))
            TlsAlert.Ignorable -> Unit
        }
    }

    private inline fun withFragments(
        handshakeBytes: ReadBuffer,
        take: (HandshakeFragment) -> Unit,
    ) {
        val fragments = HandshakeFragment.decodeAll(handshakeBytes) ?: return
        // Each fragment body is a `sliceOf` the record — a BORROW, and on a pooled buffer a reference. The
        // reassembler copies it into its own assembly buffer, so the borrow is spent the moment `take`
        // returns; releasing it is what stops one inbound handshake message pinning one chunk for good.
        try {
            for (fragment in fragments) take(fragment)
        } finally {
            fragments.releaseDecodedViews()
        }
    }

    private fun HandshakeType.isHello() = this == HandshakeType.ClientHello || this == HandshakeType.ServerHello

    /** The hellos travel in clear text and nothing else does; once the peer has proven them, clear text cannot add to the handshake. */
    private fun onClearText(
        fragment: HandshakeFragment,
        arrival: Arrival,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        when (val current = phase) {
            is Dtls13Phase.InClearText ->
                if (isExpected(fragment)) {
                    // A server is made for one first ClientHello; another one gets a server of its own (DtlsEngine).
                    if (role == DtlsRole.Server && fragment.messageSeq == 0 && current.candidates.all.size > 1) {
                        return current.candidates.note(fragment, arrival)
                    }
                    val outcome = current.candidates.offer(fragment, arrival) { at, said -> react(at, said, out, now) }
                    if (outcome is Candidates.Outcome.Hopeless) fail(outcome.why)
                }
            is Dtls13Phase.Established -> if (fragment.msgType.isHello()) onMessageAfterTheEnd(current, fragment)
            Dtls13Phase.NotStarted, is Dtls13Phase.Protected, is Dtls13Phase.Ended -> Unit
        }
    }

    /** A side sends one hello, and a second one after a HelloRetryRequest. */
    private fun isExpected(fragment: HandshakeFragment): Boolean =
        fragment.messageSeq <= 1 &&
            fragment.msgType == if (role == DtlsRole.Client) HandshakeType.ServerHello else HandshakeType.ClientHello

    private fun parses(message: HandshakeMessage): Boolean =
        when (role) {
            DtlsRole.Client -> ServerHello.isWellFormed(message.body)
            DtlsRole.Server -> ClientHello.isWellFormed(message.body)
        }

    /** The one place that says which hello each step takes. */
    private fun react(
        at: Candidate13,
        said: Said,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls13Step, Flight13> =
        when (val step = at.step) {
            is Dtls13Step.AwaitServerHello -> onServerHello(at, step, said, out, now)
            Dtls13Step.AwaitClientHello -> onClientHello(at, said, Retry.MayAsk, out, now)
            is Dtls13Step.AwaitRetriedClientHello -> onClientHello(at, said, Retry.Asked(step.group), out, now)
            is Dtls13Step.Keyed -> misfit() // there is no further hello
        }

    /** This side cannot use the hello [at] was given. After a HelloRetryRequest that rests on the request as well, which may be what was damaged. */
    private fun unusable(
        at: Candidate13,
        why: DtlsEnd.Failed = DtlsEnd.Failed.Peer.NotAgreed.NothingFits,
    ): Reaction<Dtls13Step, Flight13> =
        Reaction.Refused(why, if (at.conversation.peerNumber == 0) RestsOn.TheMessage else RestsOn.WhatCameBefore)

    /** It does not go with what came before. */
    private fun misfit(): Reaction<Dtls13Step, Flight13> =
        Reaction.Refused(DtlsEnd.Failed.Peer.NotAgreed.NothingFits, RestsOn.WhatCameBefore)

    /** Everything but the hellos is protected. What does not fit here is what the peer really said, so it ends the handshake. */
    private fun onProtected(
        fragment: HandshakeFragment,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val current = phase as? Dtls13Phase.Protected ?: return
        if (fragment.msgType.isHello()) return
        // After the handshake no message is taken at all: one the peer has sent before means that it lost our last flight, anything
        // else is dropped (there is no renegotiation).
        if (current is Dtls13Phase.Established) return onMessageAfterTheEnd(current, fragment)
        current.settled.messages.offer(fragment) { message ->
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

    /**
     * In DTLS 1.3 the client sends the last flight, so only it may have to send it again. A finished
     * peer that answered too would be answered in turn, for ever where the round trip exceeds the limit on it.
     */
    private fun onMessageAfterTheEnd(
        current: Dtls13Phase.Established,
        fragment: HandshakeFragment,
    ) {
        if (role == DtlsRole.Client && current.settled.messages.isRetransmission(fragment)) peerRetransmitAfterEstablished = true
    }

    /** The one place that says which protected message each phase takes. Everything else ends the handshake. */
    private fun handle(
        message: HandshakeMessage,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ) {
        val type = message.msgType
        when (val current = phase) {
            is Dtls13Phase.AwaitEncryptedExtensions ->
                if (type == HandshakeType.EncryptedExtensions) {
                    current.settled.conversation.heard(message)
                    phase = Dtls13Phase.AwaitCertificateRequest(current.settled)
                } else {
                    unexpected()
                }
            is Dtls13Phase.AwaitCertificateRequest ->
                if (type == HandshakeType.CertificateRequest) {
                    current.settled.conversation.heard(message)
                    phase = Dtls13Phase.AuthenticatingServer(current.settled, PeerProof.AwaitCertificate)
                } else {
                    unexpected()
                }
            is Dtls13Phase.AuthenticatingServer ->
                onPeerProof(
                    message,
                    current.settled.conversation,
                    current.proof,
                    context = SERVER_CONTEXT,
                    peerSecret = current.settled.keys.serverSecret,
                    advance = { phase = Dtls13Phase.AuthenticatingServer(current.settled, it) },
                    confirmed = { peer ->
                        val settled = current.settled
                        // The application keys cover ClientHello … server Finished, so not our own flight.
                        val application = applicationKeys(settled.conversation, settled.keys)
                        settled.answerWith(clientAuthFlight(settled.conversation, settled.keys, out, now))
                        releaseFlights(except = settled.flights)
                        establish(peer, settled, application)
                    },
                )
            is Dtls13Phase.AuthenticatingClient ->
                onPeerProof(
                    message,
                    current.settled.conversation,
                    current.proof,
                    context = CLIENT_CONTEXT,
                    peerSecret = current.settled.keys.clientSecret,
                    advance = { phase = Dtls13Phase.AuthenticatingClient(current.settled, current.application, it) },
                    confirmed = { peer -> establish(peer, current.settled, current.application) },
                )
            Dtls13Phase.NotStarted, is Dtls13Phase.InClearText, is Dtls13Phase.Established, is Dtls13Phase.Ended -> Unit
        }
    }

    private fun unexpected() = fail(DtlsEnd.Failed.Peer.NotAgreed.NothingFits)

    /** Certificate, CertificateVerify, Finished: the same three steps in both roles (RFC 8446 section 4.4). */
    private inline fun onPeerProof(
        message: HandshakeMessage,
        conversation: Conversation,
        proof: PeerProof,
        context: String,
        peerSecret: ReadBuffer,
        advance: (PeerProof) -> Unit,
        confirmed: (AuthenticatedPeer) -> Unit,
    ) {
        when (proof) {
            PeerProof.AwaitCertificate -> {
                if (message.msgType != HandshakeType.Certificate) return unexpected()
                val der = Tls13Bodies.parseCertificate13(message.body) ?: return fail(DtlsEnd.Failed.Peer.Unverified.NoCertificate)
                val received =
                    try {
                        val fingerprint = SelfSignedCertificate.fingerprintOf(der, factory)
                        if (!expected().admits(fingerprint)) return fail(DtlsEnd.Failed.Peer.Unverified.OtherCertificate)
                        ReceivedCertificate.of(der, factory)
                    } finally {
                        der.freeIfNeeded()
                    }
                when (received) {
                    is Check.Passed -> advance(PeerProof.AwaitCertificateVerify(received.value))
                    Check.Refused -> return unexpected()
                }
                conversation.heard(message)
            }
            is PeerProof.AwaitCertificateVerify -> {
                if (message.msgType != HandshakeType.CertificateVerify) return unexpected()
                when (val proven = verifyCertificate(message, conversation, proof.certificate, context)) {
                    is Check.Passed -> advance(PeerProof.AwaitFinished(proven.value))
                    Check.Refused -> return fail(DtlsEnd.Failed.Peer.Unverified.NoProof)
                }
                conversation.heard(message)
            }
            is PeerProof.AwaitFinished -> {
                if (message.msgType != HandshakeType.Finished) return unexpected()
                // The peer's description may have come after its certificate.
                if (!expected().admits(proof.certificate.fingerprint)) return fail(DtlsEnd.Failed.Peer.Unverified.OtherCertificate)
                when (val peer = verifyFinished(message, conversation, proof.certificate, peerSecret)) {
                    is Check.Passed -> {
                        conversation.heard(message)
                        confirmed(peer.value)
                    }
                    Check.Refused -> return fail(DtlsEnd.Failed.Peer.Unverified.NoProof)
                }
            }
        }
    }

    // ── client role ────────────────────────────────────────────────────────────────────────────

    private fun onServerHello(
        at: Candidate13,
        step: Dtls13Step.AwaitServerHello,
        said: Said,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls13Step, Flight13> {
        val sh = ServerHello.parse(said.message.body) ?: return unusable(at)
        // Every field of `sh` is a view over `said.message.body`, and nothing below keeps one. The reject paths are
        // many and all reachable from the wire, so the release lives in one `finally` rather than on each.
        return try {
            // A ServerHello whose Random is the HelloRetryRequest sentinel is an HRR, not a real
            // ServerHello — handle the group retry before any key-schedule work (RFC 8446 §4.1.4).
            if (Tls13Bodies.isHelloRetryRandom(sh.random)) {
                onHelloRetryRequest(at, step, said, sh, out, now)
            } else {
                onRealServerHello(at, step, said, sh)
            }
        } finally {
            sh.releaseViews()
        }
    }

    /** The one suite we offer, the empty session id we sent, and no extension but [allowed] (RFC 8446 sections 4.1.3 and 4.1.4). */
    private fun isAnswerToOurHello(
        sh: ServerHello,
        allowed: Set<ExtensionType>,
    ): Boolean =
        sh.cipherSuite.value == CipherSuiteId.TlsAes128GcmSha256.value &&
            sh.sessionId.remaining() == 0 &&
            sh.extensions.all { it.type in allowed }

    /** Keeps no view of [sh]. */
    private fun onRealServerHello(
        at: Candidate13,
        step: Dtls13Step.AwaitServerHello,
        said: Said,
        sh: ServerHello,
    ): Reaction<Dtls13Step, Flight13> {
        val versionExt = sh.extensions.firstOrNull { it.type.value == ExtensionType.SupportedVersions.value }
        if (versionExt == null || Tls13Bodies.selectedVersion(versionExt.body) != ProtocolVersion.Dtls13.value) {
            // An answer in a lower version is for the handshake that speaks it ([EitherVersion]), and not our server's until that one has
            // proven it. So it ends nothing here. A server that speaks 1.3 as well has got another offer than ours (RFC 8446 section 4.1.3).
            val why =
                if (carriesDowngradeSentinel(
                        sh.random,
                    )
                ) {
                    DtlsEnd.Failed.Peer.NotAgreed.Downgraded
                } else {
                    DtlsEnd.Failed.Peer.NotAgreed.NothingFits
                }
            return Reaction.Refused(why, RestsOn.AnotherHandshake)
        }
        if (!isAnswerToOurHello(sh, Tls13Bodies.OFFERED_EXTENSIONS)) return unusable(at)
        val ksExt = sh.extensions.firstOrNull { it.type.value == ExtensionType.KeyShare.value } ?: return unusable(at)
        val serverShare = Tls13Bodies.parseKeyShareServerHello(ksExt.body) ?: return unusable(at)
        if (!trials.takeOperations(1)) return Reaction.OutOfWork // agree
        val secret =
            try {
                // The real ServerHello MUST key_share the group we actually key-shared — our preferred group in
                // the 1-RTT case, or the HRR-requested group after a retry.
                if (serverShare.group != step.offer.group.namedGroup) return unusable(at)
                step.offer.ecdhe.agree(serverShare.point)
            } finally {
                serverShare.releaseViews()
            }
        return when (secret) {
            is Check.Passed -> {
                val conversation = at.conversation.fork().also { it.heard(said.message) }
                val keys = handshakeKeys(conversation, secret.value)
                val next = Candidate13(conversation, Dtls13Step.AwaitServerFlight(keys), at.flight, Candidate.Origin.Took(said, at))
                newlyKeyed += next
                Reaction.Taken(next)
            }
            Check.Refused -> unusable(at)
        }
    }

    /** The HelloRetryRequest cookie the second ClientHello has to echo (RFC 8446 section 4.2.2). */
    private sealed interface Cookie {
        data object None : Cookie

        class Echo(
            val value: ReadBuffer,
        ) : Cookie
    }

    private fun clientHelloFlight(
        conversation: Conversation,
        offer: KeyOffer,
        cookie: Cookie,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight13 {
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
        extensions += HelloForDtls12(factory).extensions() // `supported_versions` names 1.2 as well, and the server chooses
        val legacySessionId = empty()
        val legacyCookie = empty() // DTLS 1.3 carries no legacy cookie; return-routability is the extension
        val ch =
            buildBody {
                ClientHello(
                    ProtocolVersion.Dtls12, // legacy_version; the real version is in supported_versions
                    localRandom,
                    legacySessionId,
                    legacyCookie,
                    listOf(CipherSuiteId.TlsAes128GcmSha256, HelloForDtls12.CIPHER_SUITE),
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
        if (hello == OurHello.None) hello = OurHello.Sent(copyOf(ch, factory))
        return emitFlight(listOf(plain(conversation, HandshakeType.ClientHello, ch)), out, now)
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
     * already key_share — otherwise it cannot belong to this handshake.
     */
    private fun onHelloRetryRequest(
        at: Candidate13,
        step: Dtls13Step.AwaitServerHello,
        said: Said,
        sh: ServerHello,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls13Step, Flight13> {
        if (step.retry == RetryAllowance.Used) return unusable(at) // a second HRR is illegal
        val versionExt = sh.extensions.firstOrNull { it.type.value == ExtensionType.SupportedVersions.value } ?: return unusable(at)
        if (Tls13Bodies.selectedVersion(versionExt.body) != ProtocolVersion.Dtls13.value) return unusable(at)
        if (!isAnswerToOurHello(sh, Tls13Bodies.OFFERED_EXTENSIONS + ExtensionType.Cookie)) return unusable(at)
        val ksExt = sh.extensions.firstOrNull { it.type.value == ExtensionType.KeyShare.value }
        val cookieExt = sh.extensions.firstOrNull { it.type == ExtensionType.Cookie }
        if (cookieExt != null && cookieExt.body.remaining() > MAX_COOKIE_BYTES) return unusable(at)
        val offer =
            if (ksExt == null) {
                // It only wants to see that we get what it sends to our address: the same hello again with its cookie. One that would
                // change nothing is illegal (RFC 8446 section 4.1.4).
                if (cookieExt == null) return unusable(at)
                if (!trials.takeOperations(1)) return Reaction.OutOfWork // it is an answer to anybody
                step.offer.lent()
            } else {
                val requested = Tls13Bodies.parseKeyShareSelectedGroup(ksExt.body)?.toKeyExchangeGroupOrNull() ?: return unusable(at)
                // The requested group must be one we advertised, which is what this runtime can do, and MUST differ from the one
                // we already key-shared (RFC 8446 §4.1.4).
                if (requested == step.offer.group || requested !in availableGroups) return unusable(at)
                if (!trials.takeOperations(1)) return Reaction.OutOfWork // a pair
                // Adopt the requested group and make an ephemeral key for its curve.
                when (val made = keyOffer(requested)) {
                    is Check.Passed -> made.value
                    Check.Refused -> return unusable(at, DtlsEnd.Failed.Here.NoKeyAgreement)
                }
            }
        // Transcript: message_hash(ClientHello1) ‖ HelloRetryRequest ‖ ClientHello2 ‖ … (RFC 8446 §4.4.1).
        val conversation = at.conversation.fork()
        conversation.transcript.collapseToMessageHash()
        conversation.heard(said.message)
        val cookie = if (cookieExt == null) Cookie.None else Cookie.Echo(cookieExt.body)
        val flight = clientHelloFlight(conversation, offer, cookie, out, now)
        val next = Dtls13Step.AwaitServerHello(offer, RetryAllowance.Used)
        return Reaction.Taken(Candidate(conversation, next, flight, Candidate.Origin.Took(said, at)))
    }

    private fun clientAuthFlight(
        conversation: Conversation,
        keys: HandshakeKeys,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight13 {
        val flight = mutableListOf<FlightItem13>()
        val certBody = buildBody { Tls13Bodies.certificate13Body(certificate.derEncoded, it) }
        flight += protected(conversation, HandshakeType.Certificate, certBody, keys)
        flight += buildCertificateVerify(conversation, CLIENT_CONTEXT, keys)
        flight += buildFinished(conversation, keys.clientSecret, keys)
        return emitFlight(flight, out, now)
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
        at: Candidate13,
        said: Said,
        retry: Retry,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls13Step, Flight13> {
        val ch = ClientHello.parse(said.message.body) ?: return unusable(at)
        // As on the client side: every field of `ch` is a view over `said.message.body`, and the rejects below are all
        // reachable from the wire — so one `finally` rather than a release on each.
        try {
            if (ch.cipherSuites.none { it.value == CipherSuiteId.TlsAes128GcmSha256.value }) return unusable(at)
            val ksExt = ch.extensions.firstOrNull { it.type.value == ExtensionType.KeyShare.value } ?: return unusable(at)
            val clientShare = Tls13Bodies.parseKeyShareClientHello(ksExt.body) ?: return unusable(at)
            return try {
                onKeyShare(at, said, ch, clientShare, retry, out, now)
            } finally {
                clientShare.releaseViews()
            }
        } finally {
            ch.releaseViews()
        }
    }

    private fun onKeyShare(
        at: Candidate13,
        said: Said,
        ch: ClientHello,
        clientShare: Tls13Bodies.KeyShareEntry,
        retry: Retry,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls13Step, Flight13> {
        when (retry) {
            Retry.MayAsk -> {
                // If the client key-shared a different group than the one we prefer but DID advertise ours in
                // supported_groups, ask it to retry (RFC 8446 §4.1.4). `preferredGroup` is the group this
                // runtime can honour, not merely the configured one.
                val preferred = preferredGroup ?: return unusable(at, DtlsEnd.Failed.Here.NoKeyAgreement)
                val sgExt = ch.extensions.firstOrNull { it.type.value == ExtensionType.SupportedGroups.value }
                val clientOffersPreferred = sgExt != null && Tls13Bodies.supportedGroupsContains(sgExt.body, preferred.namedGroup)
                if (clientShare.group != preferred.namedGroup && clientOffersPreferred) {
                    // Transcript over CH1 collapses to message_hash before the HRR (RFC 8446 §4.4.1).
                    val conversation = at.conversation.fork().also { it.heard(said.message) }
                    conversation.transcript.collapseToMessageHash()
                    val flight = helloRetryRequestFlight(conversation, preferred, out, now)
                    val next = Dtls13Step.AwaitRetriedClientHello(preferred)
                    return Reaction.Taken(Candidate(conversation, next, flight, Candidate.Origin.Took(said, at)))
                }
            }
            is Retry.Asked -> if (clientShare.group != retry.group.namedGroup) return unusable(at)
        }
        // Adopt whichever supported group the client key-shared. `availableGroups` rather than the full enum: a
        // group we recognise but cannot perform is not one we may adopt.
        val shared = clientShare.group.toKeyExchangeGroupOrNull() ?: return unusable(at)
        if (shared !in availableGroups) return unusable(at, DtlsEnd.Failed.Here.NoKeyAgreement)
        if (!trials.takeOperations(3)) return Reaction.OutOfWork // a pair, agree, sign
        val offer =
            when (val made = keyOffer(shared)) {
                is Check.Passed -> made.value
                Check.Refused -> return unusable(at, DtlsEnd.Failed.Here.NoKeyAgreement)
            }
        return try {
            when (val secret = offer.ecdhe.agree(clientShare.point)) {
                is Check.Passed -> {
                    val conversation = at.conversation.fork().also { it.heard(said.message) }
                    answerWithServerFlight(at, said, conversation, offer, secret.value, out, now)
                }
                Check.Refused -> unusable(at)
            }
        } finally {
            offer.release()
        }
    }

    /**
     * Emit a HelloRetryRequest (RFC 8446 §4.1.4): a plaintext ServerHello (epoch 0) whose `Random` is the
     * fixed HRR sentinel, carrying `supported_versions` (DTLS 1.3) and a `key_share` naming the group we
     * want. No key schedule runs — the real ServerHello follows the client's retried ClientHello.
     */
    private fun helloRetryRequestFlight(
        conversation: Conversation,
        group: KeyExchangeGroup,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight13 {
        val retryRandom = Tls13Bodies.helloRetryRandom(factory)
        val legacySessionId = empty()
        val extensions =
            listOf(
                Tls13Bodies.supportedVersionsServerHello(factory),
                Tls13Bodies.keyShareHelloRetryRequest(group.namedGroup, factory),
            )
        val hrr =
            buildBody {
                ServerHello(ProtocolVersion.Dtls12, retryRandom, legacySessionId, CipherSuiteId.TlsAes128GcmSha256, extensions).bodyInto(it)
            }
        // Copied into `hrr` above; nothing retains them.
        retryRandom.freeIfNeeded()
        legacySessionId.freeIfNeeded()
        for (extension in extensions) extension.body.freeIfNeeded()
        return emitFlight(listOf(plain(conversation, HandshakeType.ServerHello, hrr)), out, now)
    }

    /** Consumes [ecdheSecret] and [conversation]. */
    private fun answerWithServerFlight(
        at: Candidate13,
        said: Said,
        conversation: Conversation,
        offer: KeyOffer,
        ecdheSecret: PlatformBuffer,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Reaction<Dtls13Step, Flight13> {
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
        val flight = mutableListOf<FlightItem13>()
        flight += plain(conversation, HandshakeType.ServerHello, sh)
        val keys = handshakeKeys(conversation, ecdheSecret)
        // The rest of the flight is protected under the handshake traffic keys (epoch 2).
        flight += protected(conversation, HandshakeType.EncryptedExtensions, Tls13Bodies.encryptedExtensionsEmpty(factory), keys)
        flight += protected(conversation, HandshakeType.CertificateRequest, Tls13Bodies.certificateRequest13Body(factory), keys)
        val certBody = buildBody { Tls13Bodies.certificate13Body(certificate.derEncoded, it) }
        flight += protected(conversation, HandshakeType.Certificate, certBody, keys)
        flight += buildCertificateVerify(conversation, SERVER_CONTEXT, keys)
        flight += buildFinished(conversation, keys.serverSecret, keys)
        // The application keys cover ClientHello … server Finished.
        val step = Dtls13Step.AwaitClientFlight(keys, applicationKeys(conversation, keys))
        val next = Candidate13(conversation, step, emitFlight(flight, out, now), Candidate.Origin.Took(said, at))
        newlyKeyed += next
        return Reaction.Taken(next)
    }

    // ── key schedule ─────────────────────────────────────────────────────────────────────────────

    /** Consumes [ecdheSecret]; the transcript has to end with the ServerHello. */
    private fun handshakeKeys(
        conversation: Conversation,
        ecdheSecret: PlatformBuffer,
    ): HandshakeKeys {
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
        return withTranscriptHash(conversation) { thChSh ->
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
    private fun applicationKeys(
        conversation: Conversation,
        keys: HandshakeKeys,
    ): ApplicationKeys =
        withTranscriptHash(conversation) { thChSFin ->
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

    override fun pathMeasured(roundTrip: Duration) = timer.pathMeasured(roundTrip)

    override val hasOpenedKeys: Boolean get() = phase is Dtls13Phase.Protected

    override fun exportKeyingMaterial(
        label: String,
        context: ReadBuffer?,
        length: Int,
    ): ReadBuffer? {
        val established = phase as? Dtls13Phase.Established ?: return null
        return schedule.exportKeyingMaterial(established.application.exporterMaster, label, context, length)
    }

    private fun buildFinished(
        conversation: Conversation,
        baseSecret: ReadBuffer,
        keys: HandshakeKeys,
    ): FlightItem13 =
        withTranscriptHash(
            conversation,
        ) { hash -> protected(conversation, HandshakeType.Finished, schedule.verifyData(baseSecret, hash), keys) }

    private fun verifyFinished(
        message: HandshakeMessage,
        conversation: Conversation,
        certificate: ProvenCertificate,
        baseSecret: ReadBuffer,
    ): Check<AuthenticatedPeer> {
        val expected = withTranscriptHash(conversation) { schedule.verifyData(baseSecret, it) }
        return try {
            AuthenticatedPeer.confirm(certificate, expected, message.body)
        } finally {
            expected.freeIfNeeded()
        }
    }

    // ── CertificateVerify (RFC 8446 §4.4.3) ───────────────────────────────────────────────────────

    private fun buildCertificateVerify(
        conversation: Conversation,
        context: String,
        keys: HandshakeKeys,
    ): FlightItem13 {
        val input = withTranscriptHash(conversation) { certVerifyInput(context, it) }
        val raw = blockingSignatures().ops.signBlocking(certificate.signingKey, input)
        val derSig = if (ecdsaSignatureEncoding == EcdsaSignatureEncoding.Der) raw else ecdsaSignatureToDer(SignatureScheme.EcdsaP256, raw)
        val body = buildBody { CertificateVerify(SignatureSchemeId.EcdsaSecp256r1Sha256, derSig).bodyInto(it) }
        // The signed input, the raw r‖s signature and (where it differs) its DER re-encode are all spent
        // once the body carries the bytes. `raw === derSig` on targets that sign in DER already.
        input.freeIfNeeded()
        if (derSig !== raw) raw.freeIfNeeded()
        derSig.freeIfNeeded()
        return protected(conversation, HandshakeType.CertificateVerify, body, keys)
    }

    private fun verifyCertificate(
        message: HandshakeMessage,
        conversation: Conversation,
        certificate: ReceivedCertificate,
        context: String,
    ): Check<ProvenCertificate> {
        val cv = CertificateVerify.parse(message.body) ?: return Check.Refused
        // The signature covers the transcript up to (not including) this CertificateVerify — the current hash.
        val signed = withTranscriptHash(conversation) { certVerifyInput(context, it) }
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
    ): FlightItem13 = FlightItem13.Plain(framed(conversation, msgType, body))

    private fun protected(
        conversation: Conversation,
        msgType: HandshakeType,
        body: ReadBuffer,
        keys: HandshakeKeys,
    ): FlightItem13 = FlightItem13.Protected(framed(conversation, msgType, body), keys.protection)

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

    private fun emitFlight(
        items: List<FlightItem13>,
        out: MutableList<ReadBuffer>,
        now: Instant,
    ): Flight13 {
        for (item in items) out += emit(item)
        timer.sent(now)
        return Flight13(items).also { flights += it }
    }

    private fun emit(item: FlightItem13): ReadBuffer =
        when (item) {
            is FlightItem13.Plain ->
                encode(
                    DtlsRecord(ContentType.Handshake, ProtocolVersion.Dtls12, EPOCH_0, numbers.take(), item.payload),
                )
            is FlightItem13.Protected ->
                item.protection.seal(item.payload, ContentType.Handshake.value, EPOCH_HANDSHAKE, epoch2Seq++)
        }

    // ── terminal transitions ──────────────────────────────────────────────────────────────────────

    private fun establish(
        peer: AuthenticatedPeer,
        settled: Settled13,
        application: ApplicationKeys,
    ) {
        timer.stop()
        forgetWhatWasSaid(settled)
        phase = Dtls13Phase.Established(settled, application, DtlsState.Established(peer.fingerprint, DtlsVersion.Dtls13))
    }

    /** All that is needed of what was said is the client's last flight, which the server may ask for again. */
    private fun forgetWhatWasSaid(settled: Settled13) {
        settled.conversation.close()
        if (role == DtlsRole.Server) {
            settled.answerWith(SILENCE)
            releaseFlights(except = emptyList())
        }
        forgetHello()
    }

    private fun forgetHello() {
        (hello as? OurHello.Sent)?.body?.freeIfNeeded()
        hello = OurHello.None
    }

    private fun fail(reason: DtlsEnd.Failed) = end(reason)

    /** Terminal: the keys go now, so nothing after this can use them. */
    private fun end(state: DtlsState) {
        timer.stop()
        val last = phase
        phase = Dtls13Phase.Ended(state)
        held.close()
        when (last) {
            is Dtls13Phase.InClearText -> last.candidates.close()
            is Dtls13Phase.Protected -> {
                last.settled.release()
                (last as? Dtls13Phase.AuthenticatingClient)?.application?.release()
                (last as? Dtls13Phase.Established)?.application?.release()
            }
            Dtls13Phase.NotStarted, is Dtls13Phase.Ended -> Unit
        }
        releaseFlights(except = emptyList())
    }

    private fun stateNow(): DtlsState =
        when (val p = phase) {
            is Dtls13Phase.Established -> p.state
            is Dtls13Phase.Ended -> p.state
            Dtls13Phase.NotStarted, is Dtls13Phase.InClearText, is Dtls13Phase.Protected -> DtlsState.Handshaking
        }

    private fun step(
        records: List<ReadBuffer>,
        appData: List<ReadBuffer>,
    ): DtlsStep = DtlsStep(records, appData, stateNow())

    // ── downgrade protection (RFC 8446 §4.1.3) ─────────────────────────────────────────────────────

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
        val SILENCE = Flight13(emptyList())

        const val RANDOM_BYTES = 32
        const val EPOCH_0 = 0
        const val EPOCH_HANDSHAKE = 2
        const val EPOCH_APP = 3
        const val DTLS_EPOCH_OFFSET = 3
        const val DTLS_SEQUENCE_OFFSET = 5
        const val DTLS_LENGTH_OFFSET = 11 // uint16 length in the 13-byte plaintext record header
        const val MAX_MESSAGE_BYTES = 4096

        /** The cookie comes back in our ClientHello, which has to fit [MAX_MESSAGE_BYTES] with everything else in it. */
        const val MAX_COOKIE_BYTES = 3072
        const val SERVER_CONTEXT = "TLS 1.3, server CertificateVerify"
        const val CLIENT_CONTEXT = "TLS 1.3, client CertificateVerify"

        // Every (EC)DHE group this stack offers, in preference order (X25519 first, browser-matching). The
        // client lists all of these in supported_groups; the key_share carries only the configured group.
        val ALL_GROUPS: List<NamedGroup> = listOf(NamedGroup.X25519, NamedGroup.Secp256r1)
    }
}

private typealias Candidate13 = Candidate<Dtls13Step, Flight13>

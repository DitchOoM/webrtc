@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.crypto.secureRandom
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.handshake.ClientHelloGate
import com.ditchoom.webrtc.dtls.handshake.Dtls12Handshake
import com.ditchoom.webrtc.dtls.handshake.Dtls13Handshake
import com.ditchoom.webrtc.dtls.handshake.DtlsHandshakeFsm
import com.ditchoom.webrtc.dtls.handshake.GateResult
import com.ditchoom.webrtc.dtls.handshake.Refusal
import com.ditchoom.webrtc.dtls.handshake.RefusedOnce
import com.ditchoom.webrtc.dtls.handshake.Trials
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Negotiated DTLS version (RFC 6347 / 9147). [Unknown] covers a value we don't model. */
@InternalDtlsApi
public enum class DtlsVersion { Dtls12, Dtls13, Unknown }

/**
 * The (EC)DHE key-exchange group a **DTLS 1.3** client offers (RFC 8446 §4.2.7 / RFC 7748 / 8422).
 * [X25519] is the default because it is what both browser engines offer first for WebRTC — matching it
 * keeps the common path a single round trip. [Secp256r1] (NIST P-256) is the interop breadth fallback.
 *
 * The client offers **exactly one** group — this same value in both `supported_groups` and its single
 * `key_share` — so a 1.3 server can only ever select it and never needs a HelloRetryRequest. A 1.3
 * **server** ignores this field entirely: it adopts whichever supported group the peer key-shared. This
 * affects **only** the DTLS 1.3 path; DTLS 1.2 is P-256-only (its `ServerKeyExchange` is fixed to
 * secp256r1, which is what browsers use for 1.2).
 */
@InternalDtlsApi
public enum class KeyExchangeGroup { X25519, Secp256r1 }

/**
 * Construction parameters for a [DtlsEngine], all seams with production defaults (directive #2/#6).
 * The one un-seamed source of entropy is BoringSSL's internal RNG shaping the ClientHello / keys —
 * the documented ±1-datagram Tier-B drift residue (ARCHITECTURE §5.1), not a Kotlin `Random.Default`.
 *
 * @param bufferFactory buffers for the record I/O edge, and the one seam here with a **platform**
 *   consequence rather than a performance one. Every record this engine seals is handed to the ICE
 *   transport and sent **unmodified** — `IceAgentDriver.send(packet)` passes it straight to the bound
 *   `DatagramChannel` — and socket-udp's Linux (`io_uring sendmsg`) and Apple (`NWConnection`) send
 *   paths reject a buffer with no native address outright (`send requires a native-memory buffer`).
 *   The default is therefore [networkBuffer], which resolves to [BufferFactory.Default] on every
 *   platform where that is native-backed *and* still reclaimed without an explicit free —
 *   `MutableDataBuffer` (ARC) on Apple, an auto-arena `FfmAutoBuffer` on JVM 21+, a `Cleaner`-backed
 *   direct buffer on Android — and to `deterministic()` only where it is not.
 *
 *   It used to default to `managed()`, which is a GC **heap** `ByteArrayBuffer` on *every* target and
 *   so could not be sent on Apple at all (webrtc#125). The rationale recorded here for that choice —
 *   that a native buffer "hands BoringSSL its own address" — described the W4 backend and has been
 *   obsolete since the W4b flip made the engine pure Kotlin; BoringSSL survives only as a `linuxTest`
 *   differential oracle. Verify before propagating.
 *
 *   **Kotlin/Native Linux is the one target that reaches the fallback**: `deterministic()` is
 *   `malloc`-backed and freed by hand, so on that target — and only there — a buffer nobody releases
 *   stays allocated. Every seam this engine touches is owned: a record is the caller's to free once it
 *   has been sent (`PureKotlinDtls.apply`), a datagram fed to [DtlsEngine.onDatagram] is the caller's to
 *   free after the step, and `DtlsRecordSeamOwnershipTest` gates that at zero outstanding chunks for both
 *   negotiated versions. webrtc#125 ends when `buffer` gives that target a GC-managed native buffer,
 *   after which [networkBuffer] picks `Default` back up on its own.
 * @param enableDtls13 negotiate up to DTLS 1.3; min always stays 1.2 (§11.3). **On by default**: both
 *   major browser engines now ship DTLS 1.3 for WebRTC (Firefox in Release, Chrome/BoringSSL on by
 *   default since the libwebrtc flip in 2025), and BoringSSL itself defaults to it. Version negotiation
 *   falls back to 1.2 for peers that lack 1.3 — notably Pion, whose released v3 is still 1.2-only. Set
 *   this false to pin 1.2 (e.g. to reproduce a 1.2-only interop lane).
 * @param keyExchangeGroup the (EC)DHE group a **DTLS 1.3 client** offers — [KeyExchangeGroup.X25519] by
 *   default, matching what browsers offer first. The client lists only this group (in both
 *   `supported_groups` and its single `key_share`), so the server never HelloRetryRequests. A 1.3 server
 *   ignores it and follows the peer's key_share; the 1.2 path is P-256-only regardless. See [KeyExchangeGroup].
 * @param maxDatagramSize the largest record datagram we read out of the backend in one step.
 * @param handshakeTimeout how long a driver waits for the handshake before failing it with
 *   [DtlsFailureReason.HandshakeTimeout]. DTLS itself retransmits a lost flight with exponential
 *   backoff and never gives up, so without a budget a peer that goes silent mid-handshake would hang
 *   the session forever; this is the liveness bound (ARCHITECTURE §5.3 #5: reach a state or a typed failure,
 *   never hang). Unused by the sans-io engine, which has no clock of its own — the driver enforces it.
 * @param random the injected entropy seam for the parts of the handshake the pure-Kotlin engine shapes
 *   itself — the `ClientHello`/`ServerHello` 32-byte `Random` and the cert serial. The default is the
 *   platform's CSPRNG; pass a seeded one only in a test that has to replay a handshake. (The ephemeral ECDHE keypair + the cert keypair
 *   still come from buffer-crypto's own CSPRNG, which is not seedable — the documented ±1-datagram
 *   Tier-B drift residue, not a `Random.Default`.)
 */
@InternalDtlsApi
public class DtlsConfig(
    public val bufferFactory: BufferFactory = networkBuffer(),
    public val enableDtls13: Boolean = true,
    public val keyExchangeGroup: KeyExchangeGroup = KeyExchangeGroup.X25519,
    public val maxDatagramSize: Int = 1500,
    public val handshakeTimeout: Duration = 30.seconds,
    public val random: Random = secureRandom,
)

/**
 * The observable state of a [DtlsEngine] — a sealed hierarchy where each state carries exactly the
 * data valid in it (DESIGN §4: no boolean/nullable soup). [Handshaking] → [Established] | [Failed];
 * [Closed] after an orderly shutdown. Illegal combinations are unrepresentable.
 */
@InternalDtlsApi
public sealed interface DtlsState {
    /** The handshake is in flight; records are still being exchanged. */
    @InternalDtlsApi
    public object Handshaking : DtlsState

    /**
     * The handshake completed. [peerFingerprint] is the SHA-256 of the peer's certificate — the
     * caller verifies it against the SDP-advertised `a=fingerprint` (webrtc root), since the engine
     * is signaling-agnostic.
     */
    @InternalDtlsApi
    public class Established(
        public val peerFingerprint: CertificateFingerprint,
        public val negotiatedVersion: DtlsVersion,
    ) : DtlsState

    /** An orderly close_notify was completed in both directions (or begun locally). */
    @InternalDtlsApi
    public object Closed : DtlsState

    /** The transport failed with a typed [reason]; terminal. */
    @InternalDtlsApi
    public class Failed(
        public val reason: DtlsFailureReason,
    ) : DtlsState
}

/**
 * The result of one caller-clocked step: DTLS records to put on the wire ([records]), any decrypted
 * application data produced ([applicationData]), and the resulting [state]. Buffers are owned by the
 * caller after return.
 */
@InternalDtlsApi
public class DtlsStep(
    public val records: List<ReadBuffer>,
    public val applicationData: List<ReadBuffer>,
    public val state: DtlsState,
)

/**
 * A caller-clocked, sans-io DTLS endpoint (ARCHITECTURE §5.1) — the swap that replaces the plaintext seam at
 * `DtlsTransportFactory.secure(...)`. There is no dispatcher, no `Clock.System`, no I/O and no
 * coroutine inside it: the driver (webrtc root) owns the socket and the clock, feeds this engine
 * inbound records + a virtual `now`, and puts the returned records on the wire. The DTLS
 * retransmission timers are driven off that injected `now`, so a lost-flight recovery replays
 * under `runTest` virtual time.
 *
 * This is a **pure-Kotlin** implementation: a single `commonMain` class over buffer-crypto's
 * primitives, running on every non-browser target (JVM/Android/Apple/Linux) with no native dependency.
 * It negotiates **DTLS 1.3** (`TLS_AES_128_GCM_SHA256`, RFC 9147) by default and falls back to **DTLS 1.2**
 * (`TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256`) — a client picks its version FSM from
 * [DtlsConfig.enableDtls13], a server selects by peeking the peer's ClientHello `supported_versions`.
 * Browsers never construct it — there `webRtc()` delegates to the platform
 * `RTCPeerConnection`. The BoringSSL backend that seeded this seam now lives only in `linuxTest` as a
 * differential-testing oracle (proving byte-level interop in both DTLS 1.2 and 1.3).
 *
 * `now` is an [Instant] from the driver's injected clock — the same clock model ICE and SCTP use; the
 * same value must be passed to every call within one logical instant. [nextDeadline] returns the absolute
 * instant at which [onTimeout] must next be called (null = no timer armed).
 *
 * **Identity at construction, role at [start].** The engine generates its self-signed certificate when
 * it is constructed, so [localFingerprint] is readable immediately — which is what the session layer
 * needs, because the `a=fingerprint` goes into the *offer*, long before `a=setup` negotiates who is
 * client (RFC 8842). The role is therefore not a constructor parameter: an endpoint has an identity
 * from birth and learns its role from signaling later, exactly as WebRTC models it.
 *
 * Lifecycle: construct → [start] → feed [onDatagram]/[onTimeout] until [DtlsState.Established] → [send]
 * / receive application data → [beginClose] → [close]. Not thread-safe; confine to one driver coroutine.
 */
@InternalDtlsApi
public class DtlsEngine private constructor(
    private val config: DtlsConfig,
    // Not the handshake's: [localFingerprint] is readable before the role is negotiated.
    private val certificate: SelfSignedCertificate,
    private val ownership: Ownership,
) {
    /** With a certificate of its own, which [close] frees. */
    public constructor(config: DtlsConfig) :
        this(config, SelfSignedCertificate.generate(config.bufferFactory, config.random), Ownership.Own)

    /** With [certificate], which is lent to it. */
    @InternalDtlsApi
    public constructor(config: DtlsConfig, certificate: DtlsCertificate) : this(config, certificate.selfSigned, Ownership.Lent)

    private enum class Ownership { Own, Lent }

    /** Which part of the engine is at work. */
    private sealed interface Stage {
        data object Created : Stage

        /**
         * A server until its peer has proven its ClientHello, which decides the version. Each different one that came has a handshake of its own
         * in [answers]; the last of them is the one the peer spoke for last, and only that one's flight is repeated.
         */
        class Answering(
            val gate: ClientHelloGate,
            val answers: ArrayList<Answer> = ArrayList(1),
            val trials: Trials = Trials(),
        ) : Stage {
            /** The hellos that this side cannot use. */
            val refused = HashMap<HandshakeMessage, RefusedOnce>()
        }

        class Running(
            val fsm: DtlsHandshakeFsm,
        ) : Stage

        class Ended(
            val state: DtlsState,
        ) : Stage
    }

    private class Answer(
        val hello: HandshakeMessage,
        val fsm: DtlsHandshakeFsm,
    )

    private var stage: Stage = Stage.Created
    private var closed = false

    /** The last resort: no datagram may throw out of this engine into the caller's scope. */
    private val guard =
        FailureGuard { thrown ->
            (thrown as? DtlsException)?.reason ?: DtlsFailureReason.Internal(thrown.message ?: thrown.toString())
        }

    /**
     * Our own certificate's SHA-256 fingerprint — the `a=fingerprint` we advertise. Readable from
     * construction, before [start], so it can be put in the offer (see the class note on role).
     */
    public val localFingerprint: CertificateFingerprint get() = certificate.fingerprint

    /**
     * Adopt [role] (from the negotiated `a=setup`) and begin the handshake. A [DtlsRole.Client] sends the
     * ClientHello immediately (its version FSM chosen from [DtlsConfig.enableDtls13]) and this returns its
     * first flight. A [DtlsRole.Server] defers: it selects 1.3 or 1.2 by the peer's ClientHello
     * `supported_versions` once a whole one has arrived (real version negotiation), so this returns no records.
     * Call exactly once, before any [onDatagram].
     */
    public fun start(
        role: DtlsRole,
        now: Instant,
    ): DtlsStep {
        check(stage == Stage.Created) { "DtlsEngine.start(role, now) called twice" }
        return guarded {
            when (role) {
                DtlsRole.Client -> newHandshake(config.enableDtls13, role).also { stage = Stage.Running(it) }.start(now)
                DtlsRole.Server -> {
                    stage = Stage.Answering(ClientHelloGate(config.bufferFactory))
                    idle(DtlsState.Handshaking)
                }
            }
        }
    }

    private fun idle(state: DtlsState) = DtlsStep(emptyList(), emptyList(), state)

    private inline fun guarded(step: () -> DtlsStep): DtlsStep = guard.run(onFailure = ::breakDown, step)

    /** The engine is in no state it can go on from: free what it holds and stay failed. */
    private fun breakDown(reason: DtlsFailureReason): DtlsStep {
        val broken = stage
        val failed = DtlsState.Failed(reason)
        stage = Stage.Ended(failed)
        guard.run(onFailure = {}) { broken.release() }
        return idle(failed)
    }

    private fun Stage.release() =
        when (this) {
            is Stage.Answering -> {
                gate.close()
                for (answer in answers) answer.fsm.close()
            }
            is Stage.Running -> fsm.close()
            Stage.Created, is Stage.Ended -> Unit
        }

    /** Feed one inbound DTLS record datagram; drives the handshake or decrypts application data. */
    public fun onDatagram(
        record: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        check(stage != Stage.Created) { "DtlsEngine.start(role, now) must be called before driving the engine" }
        return guarded {
            when (val current = stage) {
                is Stage.Running -> current.fsm.onDatagram(record, now)
                is Stage.Answering -> onDatagramOfUnproven(current, record, now)
                is Stage.Ended -> idle(current.state)
                Stage.Created -> idle(DtlsState.Handshaking)
            }
        }
    }

    private fun onDatagramOfUnproven(
        current: Stage.Answering,
        datagram: ReadBuffer,
        now: Instant,
    ): DtlsStep {
        val records = mutableListOf<ReadBuffer>()
        for (answer in current.answers) {
            val step = answer.fsm.onDatagram(datagram, now)
            records += step.records
            if (answer.fsm.standing == DtlsHandshakeFsm.Standing.Proven) {
                stage = Stage.Running(answer.fsm)
                current.gate.close()
                for (other in current.answers) if (other !== answer) other.fsm.close()
                return DtlsStep(records, step.applicationData, step.state)
            }
        }
        var ending: Refusal = Refusal.None
        current.gate.offer(datagram, now) { result ->
            when (result) {
                is GateResult.Hello -> records += answer(current, result, now).records
                is GateResult.HeardAgain -> {
                    val refusal = current.refused[result.message]
                    if (refusal != null &&
                        result.others == 0 &&
                        refusal.isConfirmedBy(result.arrival)
                    ) {
                        ending = Refusal.Because(refusal.why)
                    }
                    current.answers.firstOrNull { it.hello === result.message }?.let {
                        current.answers -= it
                        current.answers += it
                    }
                }
            }
        }
        (ending as? Refusal.Because)?.let { return breakDown(it.why) }
        return DtlsStep(records, emptyList(), DtlsState.Handshaking)
    }

    private fun answer(
        current: Stage.Answering,
        hello: GateResult.Hello,
        now: Instant,
    ): DtlsStep =
        try {
            val fsm = newHandshake(useDtls13 = config.enableDtls13 && hello is GateResult.OffersDtls13, DtlsRole.Server, current.trials)
            fsm.start(now) // a server sends nothing here; it answers the hello
            fsm.onDatagram(hello.record, now).also {
                if (it.records.isEmpty()) {
                    fsm.lastRefusal()?.let { why -> current.refused[hello.message] = RefusedOnce(why, hello.arrival) }
                    fsm.close()
                } else {
                    current.answers += Answer(hello.message, fsm)
                }
            }
        } finally {
            hello.record.freeIfNeeded()
        }

    /**
     * What to report when the time for the handshake is over: why the peer's last message did not fit, or that nothing came. A peer
     * that cannot be talked to shows earlier, when it repeats what this side cannot use.
     */
    public val whyUnfinished: DtlsFailureReason
        get() =
            when (val current = stage) {
                is Stage.Running -> current.fsm.lastRefusal()
                is Stage.Answering ->
                    if (current.answers.isEmpty()) {
                        current.refused.values
                            .firstOrNull()
                            ?.why
                    } else {
                        current.answers
                            .last()
                            .fsm
                            .lastRefusal()
                    }
                Stage.Created, is Stage.Ended -> null
            } ?: DtlsFailureReason.HandshakeTimeout

    private fun DtlsHandshakeFsm.lastRefusal(): DtlsFailureReason? =
        ((standing as? DtlsHandshakeFsm.Standing.Unproven)?.lastRefusal as? Refusal.Because)?.why

    /** Fire an expired DTLS timer (retransmits the current flight). */
    public fun onTimeout(now: Instant): DtlsStep =
        guarded {
            when (val current = stage) {
                is Stage.Running -> current.fsm.onTimeout(now)
                is Stage.Answering ->
                    current.answers
                        .lastOrNull()
                        ?.fsm
                        ?.onTimeout(now) ?: idle(DtlsState.Handshaking)
                is Stage.Ended -> idle(current.state)
                Stage.Created -> idle(DtlsState.Handshaking)
            }
        }

    /** Encrypt and enqueue application data once [DtlsState.Established]. */
    public fun send(
        applicationData: ReadBuffer,
        now: Instant,
    ): DtlsStep =
        guarded {
            when (val current = stage) {
                is Stage.Running -> current.fsm.sealApplicationData(applicationData, now)
                is Stage.Ended -> idle(current.state)
                Stage.Created, is Stage.Answering -> idle(DtlsState.Handshaking)
            }
        }

    /** Begin an orderly close (queues a close_notify to send). */
    public fun beginClose(now: Instant): DtlsStep =
        guarded {
            when (val current = stage) {
                is Stage.Running -> current.fsm.beginClose(now)
                Stage.Created, is Stage.Answering, is Stage.Ended -> {
                    current.release()
                    stage = Stage.Ended(DtlsState.Closed)
                    idle(DtlsState.Closed)
                }
            }
        }

    /** Absolute epoch-micros at which [onTimeout] must next run, or null if no timer is armed. */
    public fun nextDeadline(now: Instant): Instant? =
        when (val current = stage) {
            is Stage.Running -> current.fsm.nextDeadline(now)
            is Stage.Answering ->
                current.answers
                    .lastOrNull()
                    ?.fsm
                    ?.nextDeadline(now)
            Stage.Created, is Stage.Ended -> null
        }

    /**
     * Export keying material once [DtlsState.Established] — the TLS exporter (RFC 5705 for DTLS 1.2,
     * RFC 8446 §7.5 for DTLS 1.3) that **DTLS-SRTP** (RFC 5764) derives its SRTP keys from. Returns [length]
     * pseudo-random bytes bound to [label] and optional [context] (null = no context, the DTLS-SRTP case),
     * or null before the handshake completes. Both peers derive identical material from the shared secret,
     * so a caller can slice it into the SRTP client/server key+salt (Phase-2 media). The result is
     * caller-owned. Mirrors BoringSSL's `SSL_export_keying_material`.
     */
    public fun exportKeyingMaterial(
        label: String,
        context: ReadBuffer?,
        length: Int,
    ): ReadBuffer? = (stage as? Stage.Running)?.fsm?.exportKeyingMaterial(label, context, length)

    /** Free any handshake key material, and the certificate if it is this engine's own. Idempotent. */
    public fun close() {
        if (closed) return
        closed = true
        val last = stage
        stage = Stage.Ended((last as? Stage.Ended)?.state ?: DtlsState.Closed)
        last.release()
        if (ownership == Ownership.Own) certificate.close()
    }

    private fun newHandshake(
        useDtls13: Boolean,
        role: DtlsRole,
        trials: Trials = Trials(),
    ): DtlsHandshakeFsm =
        if (useDtls13) {
            Dtls13Handshake(config, role, certificate, trials)
        } else {
            Dtls12Handshake(config, role, certificate, trials)
        }
}

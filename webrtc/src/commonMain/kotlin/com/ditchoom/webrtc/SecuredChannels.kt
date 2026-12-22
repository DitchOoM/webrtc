package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.dtls.CertificateFingerprint
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsMachine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sdp.Fingerprint

/**
 * The proof that the peer on the wire holds the certificate its description promised (RFC 8827 section 6.5). Only [compare] makes
 * one, and nothing opens the data channel layer without one.
 */
internal class VerifiedPeer private constructor() {
    sealed interface Comparison {
        class Same(
            val peer: VerifiedPeer,
        ) : Comparison

        data object Different : Comparison
    }

    companion object {
        fun compare(
            promised: CertificateFingerprint,
            presented: CertificateFingerprint,
        ): Comparison = if (promised == presented) Comparison.Same(VerifiedPeer()) else Comparison.Different
    }
}

/** The peer's `a=fingerprint` as a digest that can be compared, or that there is none. */
internal sealed interface PromisedFingerprint {
    class Usable(
        val digest: CertificateFingerprint,
    ) : PromisedFingerprint

    /** None was given, or it is not the SHA-256 of a certificate: the peer cannot be verified and is refused (RFC 8827). */
    data object Missing : PromisedFingerprint

    companion object {
        private const val SHA256_HEX_DIGITS = 64

        fun of(fingerprint: Fingerprint): PromisedFingerprint {
            val hex = fingerprint.value.replace(":", "")
            val usable =
                fingerprint.hashFunction.equals("sha-256", ignoreCase = true) &&
                    hex.length == SHA256_HEX_DIGITS &&
                    hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            return if (usable) Usable(CertificateFingerprint.ofHex(hex)) else Missing
        }
    }
}

/**
 * The layer between DTLS and the data channels, which are not there until the peer is verified: the first call from below compares
 * the certificate the handshake ended with against the one that was [promised], before a byte or a flush goes up. A peer that is
 * someone else gets nothing and is told nothing.
 */
internal class VerifiedPeerGate(
    private val promised: CertificateFingerprint,
    private val handshake: () -> DtlsState,
    private val open: (VerifiedPeer) -> DataChannelMachine,
) : DatagramMachine {
    sealed interface Stage {
        data object Unproven : Stage

        class Proven(
            val channels: DataChannelMachine,
        ) : Stage

        data object Refused : Stage
    }

    var stage: Stage = Stage.Unproven
        private set

    private fun prove(): Stage {
        if (stage != Stage.Unproven) return stage
        val established = handshake() as? DtlsState.Established ?: return stage
        stage =
            when (val comparison = VerifiedPeer.compare(promised, established.peerFingerprint)) {
                is VerifiedPeer.Comparison.Same -> Stage.Proven(open(comparison.peer))
                VerifiedPeer.Comparison.Different -> Stage.Refused
            }
        return stage
    }

    override fun onDatagram(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
        now: Nanos,
    ) = when (val s = prove()) {
        is Stage.Proven -> s.channels.onDatagram(from, on, payload, mark, now)
        Stage.Unproven, Stage.Refused -> Unit
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) = when (val s = stage) {
        is Stage.Proven -> s.channels.onPeerRefused(peer, on, why, now)
        Stage.Unproven, Stage.Refused -> Unit
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) = when (val s = stage) {
        is Stage.Proven -> s.channels.onLinkLost(on, why, now)
        Stage.Unproven, Stage.Refused -> Unit
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake =
        when (val s = prove()) {
            is Stage.Proven -> s.channels.onFlush(out, now)
            Stage.Unproven, Stage.Refused -> DatagramWake.Idle
        }
}

/**
 * The place of the secured half of a session above ICE. It is empty until the descriptions have settled this side's DTLS role and
 * the peer's fingerprint ([secure]); what arrives before is dropped, and the peer sends it again.
 */
internal class SecuredSlot(
    private val local: PeerKey,
    private val peer: PeerKey,
    private val engine: DtlsEngine,
    private val config: DtlsConfig,
    private val open: (VerifiedPeer, DtlsRole) -> DataChannelMachine,
) : DatagramMachine {
    sealed interface Stage {
        data object Waiting : Stage

        class Running(
            val role: DtlsRole,
            val dtls: DtlsMachine,
            val gate: VerifiedPeerGate,
        ) : Stage {
            /** When the handshake must be over; counted from the first flush, which is when a pair can carry it. */
            var until: Nanos = Nanos(0)
            var flushed = false
        }

        class Failed(
            val reason: DtlsFailureReason,
        ) : Stage
    }

    var stage: Stage = Stage.Waiting
        private set

    /** The data channels, once the peer is verified. */
    val channels: DataChannelMachine?
        get() = ((stage as? Stage.Running)?.gate?.stage as? VerifiedPeerGate.Stage.Proven)?.channels

    fun secure(
        role: DtlsRole,
        promised: PromisedFingerprint,
    ) {
        if (stage != Stage.Waiting) return
        when (promised) {
            PromisedFingerprint.Missing -> fail(DtlsFailureReason.FingerprintMissing)
            is PromisedFingerprint.Usable -> {
                lateinit var dtls: DtlsMachine
                val gate = VerifiedPeerGate(promised.digest, { dtls.state }) { open(it, role) }
                dtls = DtlsMachine(engine, role, local, peer, gate, config.bufferFactory, config.maxDatagramSize)
                stage = Stage.Running(role, dtls, gate)
            }
        }
    }

    /** Starts the handshake and its clock. */
    private fun begin(
        s: Stage.Running,
        now: Nanos,
    ) {
        s.flushed = true
        s.until = Nanos(now.raw + config.handshakeTimeout.inWholeNanoseconds)
        val none = config.bufferFactory.allocate(1.bytes)
        none.setLimit(0)
        s.dtls.onFlush(NoRoom(none), now)
        none.freeIfNeeded()
    }

    /** Ends the secured half for [reason]; the channels, if there are any, are told their link is lost. */
    private fun fail(
        reason: DtlsFailureReason,
        now: Nanos = Nanos(0),
    ) {
        free(now)
        stage = Stage.Failed(reason)
    }

    private fun free(now: Nanos) {
        when (val s = stage) {
            Stage.Waiting -> engine.close()
            is Stage.Running -> {
                s.gate.onLinkLost(local, DatagramRefusal.Closed, now)
                s.dtls.release()
            }
            is Stage.Failed -> Unit
        }
    }

    /** Sends the peer a close_notify at the next flush. */
    fun close(now: Nanos) {
        (stage as? Stage.Running)?.dtls?.close(now)
    }

    /** Gives every layer's memory and the keys back. Call once, after the host stopped calling. */
    fun release(now: Nanos) = free(now)

    override fun onDatagram(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
        now: Nanos,
    ) {
        val s = stage as? Stage.Running ?: return
        // The peer's first flight can come in the same turn as the answer that nominated the pair, before this side's first flush.
        // A server starts by listening, so it starts now; a client has asked nothing yet that this could answer.
        // Stays here until DtlsMachine starts itself on its first call.
        if (!s.flushed) {
            if (s.role == DtlsRole.Server) {
                begin(s, now)
            } else {
                return
            }
        }
        s.dtls.onDatagram(from, on, payload, mark, now)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) {
        (stage as? Stage.Running)?.dtls?.onPeerRefused(peer, on, why, now)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) {
        (stage as? Stage.Running)?.dtls?.onLinkLost(on, why, now)
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val s = stage as? Stage.Running ?: return DatagramWake.Idle
        if (!s.flushed) begin(s, now)
        val wake = s.dtls.onFlush(out, now)
        when (val state = s.dtls.state) {
            DtlsState.Handshaking ->
                if (now.raw >= s.until.raw) fail(DtlsFailureReason.HandshakeTimeout, now) else return wake.earlier(DatagramWake.at(s.until))
            is DtlsState.Established ->
                if (s.gate.stage == VerifiedPeerGate.Stage.Refused) fail(DtlsFailureReason.FingerprintMismatch, now) else return wake
            // The peer said goodbye: nothing more will come for the channels.
            DtlsState.Closed -> s.gate.onLinkLost(local, DatagramRefusal.Closed, now)
            is DtlsState.Failed -> fail(state.reason, now)
        }
        return DatagramWake.Idle
    }
}

/** Nothing can be written now. */
private class NoRoom(
    private val none: WriteBuffer,
) : DatagramOutlet {
    override fun buffer(from: PeerKey): WriteBuffer = none

    override fun cut(
        to: PeerKey,
        mark: Ecn,
    ): Put = Put.Full

    override fun put(
        to: PeerKey,
        from: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
    ): Put = Put.Full

    override fun maxPayload(
        to: PeerKey,
        from: PeerKey,
    ): PayloadLimit = PayloadLimit.Unknown

    override fun pathEpoch(from: PeerKey): PathEpoch = PathEpoch.First

    override fun routeChanged(from: PeerKey) = Unit
}

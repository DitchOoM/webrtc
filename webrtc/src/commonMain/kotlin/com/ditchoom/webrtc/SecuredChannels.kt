package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.CertificateFingerprint
import com.ditchoom.webrtc.dtls.DtlsCertificate
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsMachine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine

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
            promised: PromisedFingerprint.AnyOf,
            presented: CertificateFingerprint,
        ): Comparison = if (presented in promised.digests) Comparison.Same(VerifiedPeer()) else Comparison.Different
    }
}

/**
 * The layer between DTLS and the data channels, which are not there until the peer is verified: the first call from below compares
 * the certificate the handshake ended with against the ones that were [promised], before a byte or a flush goes up. A peer that is
 * someone else gets nothing and is told nothing.
 */
internal class VerifiedPeerGate(
    private val promised: PromisedFingerprint.AnyOf,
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
    private val certificate: DtlsCertificate,
    private val config: DtlsConfig,
    private val open: (VerifiedPeer, DtlsRole) -> DataChannelMachine,
) : DatagramMachine {
    sealed interface Stage {
        data object Waiting : Stage

        /** The description that began the session is rolled back before anyone answered it, and the certificate went back to the connection. */
        data object GivenBack : Stage

        class Running(
            val role: DtlsRole,
            val promised: PromisedFingerprint.AnyOf,
            val dtls: DtlsMachine,
            val gate: VerifiedPeerGate,
        ) : Stage {
            var limit: Limit = Limit.NotCounting
        }

        class Failed(
            val reason: DtlsFailureReason,
        ) : Stage
    }

    /** When the handshake must be over; counted from the first flush, which is when a pair can carry it. */
    sealed interface Limit {
        data object NotCounting : Limit

        class At(
            val time: Nanos,
        ) : Limit
    }

    var stage: Stage = Stage.Waiting
        private set

    /** The data channels, once the peer is verified. */
    val channels: DataChannelMachine?
        get() = ((stage as? Stage.Running)?.gate?.stage as? VerifiedPeerGate.Stage.Proven)?.channels

    /** Whether a handshake has completed, whatever has become of it. */
    val hasAssociation: Boolean get() = (stage as? Stage.Running)?.dtls?.state.let { it != null && it != DtlsState.Handshaking }

    fun secure(
        role: DtlsRole,
        promised: PromisedFingerprint,
        now: Nanos,
    ) {
        if (stage != Stage.Waiting) return
        when (promised) {
            PromisedFingerprint.Missing -> fail(DtlsFailureReason.FingerprintMissing, now)
            is PromisedFingerprint.AnyOf -> stage = running(role, promised)
        }
    }

    private fun running(
        role: DtlsRole,
        promised: PromisedFingerprint.AnyOf,
    ): Stage.Running {
        lateinit var dtls: DtlsMachine
        val gate = VerifiedPeerGate(promised, { dtls.state }) { open(it, role) }
        dtls = DtlsMachine(DtlsEngine(config, certificate), role, local, peer, gate, config.bufferFactory, config.maxDatagramSize)
        return Stage.Running(role, promised, dtls, gate)
    }

    enum class RoleChange { Taken, Refused }

    /**
     * A later description gives this side the DTLS [role]. While no handshake has completed there is no association that would have to keep
     * its roles (RFC 8842 section 5.5): the one that was tried is dropped with all it had, and another begins with the same certificate.
     */
    fun changeRole(role: DtlsRole): RoleChange {
        val s = stage as? Stage.Running ?: return RoleChange.Taken // over, or not begun: there is no role to change
        if (s.role == role) return RoleChange.Taken
        if (s.dtls.state != DtlsState.Handshaking) return RoleChange.Refused
        s.dtls.release()
        stage = running(role, s.promised)
        return RoleChange.Taken
    }

    private fun Stage.Running.limitFrom(now: Nanos): Nanos =
        when (val l = limit) {
            Limit.NotCounting -> Nanos(now.raw + config.handshakeTimeout.inWholeNanoseconds).also { limit = Limit.At(it) }
            is Limit.At -> l.time
        }

    /** Ends the secured half for [reason], the first one given: nothing is read or written any more, and the channels lose their link. */
    fun fail(
        reason: DtlsFailureReason,
        now: Nanos,
    ) {
        val before = stage
        if (before is Stage.Failed) return
        stage = Stage.Failed(reason) // first: the channels tell their users why
        free(before, now)
    }

    private fun free(
        s: Stage,
        now: Nanos,
    ) {
        when (s) {
            Stage.Waiting -> certificate.close()
            Stage.GivenBack -> Unit
            is Stage.Running -> {
                s.gate.onLinkLost(local, DatagramRefusal.Closed, now)
                s.dtls.release()
                certificate.close()
            }
            is Stage.Failed -> Unit
        }
    }

    /** Hands the certificate back, for the session that comes after this one. Only a session nobody has answered can do this. */
    fun giveBack(): DtlsCertificate {
        check(stage == Stage.Waiting) { "a handshake has begun with it" }
        stage = Stage.GivenBack
        return certificate
    }

    /** Sends the peer a close_notify at the next flush. */
    fun close(now: Nanos) {
        (stage as? Stage.Running)?.dtls?.close(now)
    }

    /** Gives every layer's memory and the keys back. Call once, after the host stopped calling. */
    fun release(now: Nanos) = free(stage, now)

    override fun onDatagram(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
        now: Nanos,
    ) {
        (stage as? Stage.Running)?.dtls?.onDatagram(from, on, payload, mark, now)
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
        val until = s.limitFrom(now)
        val wake = s.dtls.onFlush(out, now)
        when (val state = s.dtls.state) {
            DtlsState.Handshaking ->
                if (now.raw >= until.raw) fail(DtlsFailureReason.HandshakeTimeout, now) else return wake.earlier(DatagramWake.at(until))
            is DtlsState.Established ->
                if (s.gate.stage == VerifiedPeerGate.Stage.Refused) fail(DtlsFailureReason.FingerprintMismatch, now) else return wake
            // The peer said goodbye: nothing more will come for the channels.
            DtlsState.Closed -> s.gate.onLinkLost(local, DatagramRefusal.Closed, now)
            is DtlsState.Failed -> fail(state.reason, now)
        }
        return DatagramWake.Idle
    }
}

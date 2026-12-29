package com.ditchoom.webrtc

import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.CertificateFingerprint
import com.ditchoom.webrtc.dtls.DtlsCertificate
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsMachine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsVersion
import com.ditchoom.webrtc.dtls.ExpectedPeer
import com.ditchoom.webrtc.dtls.PeerIdentity
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import kotlin.time.Duration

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
            promised: PromisedFingerprints,
            presented: CertificateFingerprint,
        ): Comparison = if (presented in promised.digests) Comparison.Same(VerifiedPeer()) else Comparison.Different
    }
}

/**
 * The layer between DTLS and the data channels, which are not there until the peer is verified: when the link is ready, who the peer has
 * proven to be ([PeerIdentity]) is compared with the certificates that were [promised], before a byte or a flush goes up. A peer that is
 * someone else gets nothing and is told nothing.
 */
internal class VerifiedPeerGate(
    private val promised: PromisedFingerprints,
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

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) {
        if (stage != Stage.Unproven) return
        when (val identity = info[DtlsMachine.PEER_IDENTITY]) {
            PeerIdentity.Unproven -> Unit
            is PeerIdentity.Proven ->
                when (val comparison = VerifiedPeer.compare(promised, identity.fingerprint)) {
                    is VerifiedPeer.Comparison.Same -> {
                        val channels = open(comparison.peer)
                        stage = Stage.Proven(channels)
                        channels.onReady(peer, on, info, now)
                    }
                    VerifiedPeer.Comparison.Different -> stage = Stage.Refused
                }
        }
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) = when (val s = stage) {
        is Stage.Proven -> s.channels.onDatagram(d, now)
        Stage.Unproven, Stage.Refused -> Unit
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = when (val s = stage) {
        is Stage.Proven -> s.channels.onCut(from, on, now)
        Stage.Unproven, Stage.Refused -> Unit
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) = when (val s = stage) {
        is Stage.Proven -> s.channels.onPeerRefused(peer, on, why, now)
        Stage.Unproven, Stage.Refused -> Unit
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) = when (val s = stage) {
        is Stage.Proven -> s.channels.onLinkLost(on, why, now)
        Stage.Unproven, Stage.Refused -> Unit
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake =
        when (val s = stage) {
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
    /** Whether both sides have agreed on the path below, so that the peer can answer the handshake. */
    private val agreed: () -> Agreed,
    private val open: (VerifiedPeer, DtlsRole) -> DataChannelMachine,
) : DatagramMachine {
    enum class Agreed { NotYet, Yes }

    sealed interface Stage {
        data object Waiting : Stage

        /** The description that began the session is rolled back before anyone answered it, and the certificate went back to the connection. */
        data object GivenBack : Stage

        class Running(
            val role: DtlsRole,
            val promised: PromisedFingerprints,
            val dtls: DtlsMachine,
            val gate: VerifiedPeerGate,
        ) : Stage {
            var limit: Limit = Limit.NotCounting
            var path: Path = Path.Untold
        }

        class Failed(
            val reason: DtlsEnd.Failed,
        ) : Stage
    }

    /** Whether [Stage.Running.dtls] was told that the pair below can carry it. */
    enum class Path { Untold, Told }

    /** What ICE has said of the path. It is said once, and a handshake may be begun after it, or a second time ([changeRole]). */
    private sealed interface Below {
        data object NotReady : Below

        class Ready(
            val info: LinkInfo,
        ) : Below
    }

    private var below: Below = Below.NotReady

    private fun Stage.Running.toldOfPath(now: Nanos): DtlsMachine {
        val ready = below
        if (path == Path.Untold && ready is Below.Ready) {
            path = Path.Told
            dtls.onReady(peer, local, ready.info, now)
        }
        return dtls
    }

    /**
     * When the handshake must be over; counted from the first flush over a path both sides have [agreed] on. Before that a pair may carry it already, but
     * the peer may not have our description, without which it can answer nothing. How long that is waited for is ICE's to say, which ends by itself.
     */
    sealed interface Limit {
        data object NotCounting : Limit

        class At(
            val time: Nanos,
        ) : Limit
    }

    var stage: Stage = Stage.Waiting
        private set

    private var roundTrip: PathRoundTrip = PathRoundTrip.NotMeasured

    private sealed interface PathRoundTrip {
        data object NotMeasured : PathRoundTrip

        class Measured(
            val time: Duration,
        ) : PathRoundTrip
    }

    /** The checks have measured the path the handshake runs over. */
    fun pathMeasured(time: Duration) {
        roundTrip = PathRoundTrip.Measured(time)
        (stage as? Stage.Running)?.dtls?.pathMeasured(time)
        channels?.pathAnswered(time)
    }

    /** The data channels, once the peer is verified. */
    val channels: DataChannelMachine?
        get() = ((stage as? Stage.Running)?.gate?.stage as? VerifiedPeerGate.Stage.Proven)?.channels

    /** What the handshake came to, while the connection it made is there. */
    val handshake: HandshakeResult
        get() {
            val running = stage as? Stage.Running ?: return HandshakeResult.NotThere
            val established = running.dtls.state as? DtlsState.Established ?: return HandshakeResult.NotThere
            return HandshakeResult.Agreed(established.negotiatedVersion, running.role)
        }

    /** Whether DTLS has failed, and of what. */
    sealed interface Broken {
        data object Not : Broken

        class By(
            val reason: DtlsEnd.Failed,
        ) : Broken
    }

    /** True to DTLS at any moment: it tells the channels of its end itself, before this slot has its turn, and they ask why. */
    val broken: Broken
        get() =
            when (val s = stage) {
                is Stage.Failed -> Broken.By(s.reason)
                is Stage.Running -> (s.dtls.state as? DtlsEnd.Failed)?.let { Broken.By(it) } ?: Broken.Not
                Stage.Waiting, Stage.GivenBack -> Broken.Not
            }

    enum class Goodbye {
        None,

        /** The peer has said it (close_notify). */
        ByPeer,

        /** Nobody could: the link DTLS had is gone, and with it the handshake or the association. ICE says so only when it is given up itself. */
        LinkLost,
    }

    /** How DTLS ended, if it did without a failure of its own ([broken]). */
    val goodbye: Goodbye
        get() =
            when ((stage as? Stage.Running)?.dtls?.state) {
                DtlsEnd.Closed -> Goodbye.ByPeer
                is DtlsEnd.LinkLost -> Goodbye.LinkLost
                null, DtlsState.Handshaking, is DtlsState.Established, is DtlsEnd.Failed -> Goodbye.None
            }

    /** Whether a handshake has completed, whatever has become of it. */
    val hasAssociation: Boolean get() = (stage as? Stage.Running)?.dtls?.state.let { it != null && it != DtlsState.Handshaking }

    fun secure(
        role: DtlsRole,
        promised: PromisedFingerprints,
    ) {
        if (stage == Stage.Waiting) stage = running(role, promised)
    }

    private fun running(
        role: DtlsRole,
        promised: PromisedFingerprints,
    ): Stage.Running {
        val gate = VerifiedPeerGate(promised) { open(it, role) }
        val engine = DtlsEngine(config, certificate).also { it.expect(ExpectedPeer.OneOf(promised.digests)) }
        val dtls = DtlsMachine(engine, role, local, peer, gate, config.bufferFactory, config.maxDatagramSize)
        (roundTrip as? PathRoundTrip.Measured)?.let { dtls.pathMeasured(it.time) }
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

    private fun Stage.Running.limitFrom(now: Nanos): Limit {
        if (limit == Limit.NotCounting && agreed() == Agreed.Yes) {
            limit = Limit.At(Nanos(now.raw + config.handshakeTimeout.inWholeNanoseconds))
        }
        return limit
    }

    /** Ends the secured half for [reason], the first one given: nothing is read or written any more, and the channels lose their link. */
    fun fail(
        reason: DtlsEnd.Failed,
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
                s.gate.onLinkLost(local, DatagramRefusal.LinkRefusal.Closed, now)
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

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) {
        below = Below.Ready(info)
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        (stage as? Stage.Running)?.toldOfPath(now)?.onDatagram(d, now)
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) {
        (stage as? Stage.Running)?.dtls?.onCut(from, on, now)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        (stage as? Stage.Running)?.dtls?.onPeerRefused(peer, on, why, now)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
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
        val wake = s.toldOfPath(now).onFlush(out, now)
        when (val state = s.dtls.state) {
            DtlsState.Handshaking ->
                when {
                    until !is Limit.At -> return wake
                    now.raw >= until.time.raw -> fail(s.dtls.whyUnfinished, now)
                    else -> return wake.earlier(DatagramWake.at(until.time))
                }
            is DtlsState.Established ->
                if (s.gate.stage ==
                    VerifiedPeerGate.Stage.Refused
                ) {
                    fail(DtlsEnd.Failed.Peer.Unverified.OtherCertificate, now)
                } else {
                    return wake
                }
            // It has told the channels, if there are any, and the session learns of it from [goodbye].
            DtlsEnd.Closed, is DtlsEnd.LinkLost -> Unit
            is DtlsEnd.Failed -> fail(state, now)
        }
        return DatagramWake.Idle
    }
}

/** What the two sides agreed on in DTLS. Our stack has one cipher suite in each version. */
@InternalWebRtcApi
public sealed interface HandshakeResult {
    @InternalWebRtcApi
    public data object NotThere : HandshakeResult

    @InternalWebRtcApi
    public class Agreed(
        public val version: DtlsVersion,
        public val ourRole: DtlsRole,
    ) : HandshakeResult
}

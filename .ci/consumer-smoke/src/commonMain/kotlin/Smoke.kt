package consumer.smoke

import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.ChannelNotCreated
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.HostNames
import com.ditchoom.webrtc.PeerConnectionState
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.WebRtcSupport
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.IceServerCredentials
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.testsuite.harness.NatType
import com.ditchoom.webrtc.testsuite.harness.NetworkImpairment
import com.ditchoom.webrtc.testsuite.harness.WebRtcHarnessScope
import com.ditchoom.webrtc.webRtc
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration.Companion.milliseconds

/**
 * Touches the published surface a real consumer configures — both `com.ditchoom:webrtc` (the consumer
 * API) and `com.ditchoom:webrtc-testsuite` (the `withWebRtcHarness` DSL) — on EVERY declared target.
 * Compiling this in commonMain is already stronger than dependency resolution: it catches an API that
 * resolves but does not compile (a wrong signature, a moved package, a type that didn't publish, a klib
 * variant missing for one target). It is deliberately not executed here; the behavioural establishment
 * runs in `jvmTest`.
 */
object Smoke {
    /** The typed NAT taxonomy the DSL exposes — referencing every variant pins the published sealed shape. */
    fun natTypes(): List<NatType> =
        listOf(
            NatType.None,
            NatType.FullCone,
            NatType.AddressRestrictedCone,
            NatType.PortRestrictedCone,
            NatType.Symmetric,
        )

    /** A netem-style impairment built through the published factory. */
    fun impairment(): NetworkImpairment =
        NetworkImpairment.of(delay = 20.milliseconds, jitter = 5.milliseconds, loss = 0.05)

    /** Configure a scenario through the DSL scope (compile-only — never invoked without a harness). */
    fun configure(scope: WebRtcHarnessScope) {
        scope.natType(NatType.Symmetric)
        scope.relayOnly()
        scope.impaired(impairment())
    }

    // ── `com.ditchoom:webrtc` — the consumer API, reached through its OWN published coordinate ─────────
    // Everything below compiles against the artifact a downstream project declares to write application
    // code, not test code. It is what proves that coordinate is independently usable.

    /** A TURN server with long-term credentials, exactly as a consumer configures one. */
    fun iceServers(): List<IceServer> =
        listOf(
            IceServer("stun:stun.example.org:3478"),
            IceServer("turn:turn.example.org:3478", IceServerCredentials.LongTerm("user", "pass")),
        )

    /** Where a consumer starts, with a setting of each part. */
    fun webRtcSupport(scope: CoroutineScope): WebRtcSupport =
        webRtc(scope) {
            iceServers = iceServers()
            ownStack { hostNames = HostNames.ResolvedOnly }
        }

    /** The data-channel shapes a consumer opens: reliable/ordered by default, and an unordered one. */
    suspend fun dataChannels(pc: PeerConnection): List<Outcome<DataChannel, ChannelNotCreated>> =
        listOf(
            pc.createDataChannel("control"),
            pc.createDataChannel("telemetry") { delivery = DeliveryOrder.Unordered },
        )

    /**
     * The sealed connection-state hierarchy a consumer must be able to `when` over exhaustively — no
     * `else` branch. If a variant is added or renamed in a published release, this stops compiling,
     * which is the whole point: it is a source-compatibility assertion the .api files cannot make.
     */
    fun describe(state: PeerConnectionState): String =
        when (state) {
            is PeerConnectionState.New -> "new"
            is PeerConnectionState.Connecting -> "connecting"
            is PeerConnectionState.Connected -> "connected"
            // Added in the ICE-restart release (RFC 8445 §9): the session is live and usable — data still
            // rides the old pair — but the pair underneath is about to change. A consumer that lumped this
            // in with `connected` would be told nothing; that it had to come here and choose is the reason
            // it is a variant rather than a flag.
            is PeerConnectionState.Restarting -> "restarting"
            // Nothing is lost yet, but the peer has stopped answering: an application can show that.
            is PeerConnectionState.NotAnswering -> "not answering"
            is PeerConnectionState.Lost -> "lost: ${state.why}"
            is PeerConnectionState.Failed -> "failed: ${state.why}"
            is PeerConnectionState.Closed -> "closed"
        }
}

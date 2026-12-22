package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.MdnsAdvertiser
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.MdnsResolution
import com.ditchoom.webrtc.ice.MdnsResolver
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.datachannel.Connection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sdp.Mid
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What to gather, asked once per ICE generation. Lives in `webrtc-ice`, beside what carries it out.
 */
public typealias IceGatheringPolicy = com.ditchoom.webrtc.ice.IceGatheringPolicy

/**
 * When a [NativePeerConnection] restarts ICE by itself (RFC 8445 §9). A sealed choice rather than a
 * `Boolean` plus a nullable monitor, which could encode "automatic restarts enabled, nothing to watch".
 *
 * The monitor is the **webrtc-owned** [NetworkMonitor] seam rather than socket's, and for a reason that
 * survives scrutiny: socket's monitor answers *"is the network up, and what link am I on"*
 * (one sealed `NetworkState` carrying a `NetworkId` of `Link(kind, handle)`), and carries **no
 * addresses at all** — while the question this policy asks is *"does the selected pair's local IP still exist"*. So
 * the two are complements, not alternatives. `webrtc-ice`'s `systemNetworkMonitor()` composes them: it
 * takes the *reactivity* from `com.ditchoom:network-monitor` (and, at the two K/N leaves only, socket
 * core) and supplies the *address enumeration* itself. Neither `webrtc` nor `webrtc-ice` `commonMain`
 * depends on socket, so the cores stay all-platform including browsers.
 *
 * A note for anyone who remembers the old reason, because it was wrong for long enough to mislead an
 * implementation: socket core no longer "vendors a second BoringSSL". Since 3.15.1 its `LinuxSockets`
 * cinterop klib embeds only `liburing.a`, and socket and `buffer-crypto` both resolve to the *same*
 * `com.ditchoom.boringssl:boringssl-canonical`, which Gradle dedupes — one BoringSSL on the link line,
 * not two. Verified by linking the production native peer on linuxX64 and linuxArm64. See #69.
 */
public sealed interface IceRestartPolicy {
    /** Only an explicit [RtcPeerConnection.restartIce] restarts. The default, and the browser's behaviour. */
    public data object Manual : IceRestartPolicy

    /**
     * Watch [monitor] and restart automatically when the interface carrying the **selected pair's base**
     * leaves the set — deliberately narrow. A blanket restart on *any* change would churn a perfectly
     * healthy session every time a VPN or virtual adapter appears.
     *
     * Automatic and manual restarts route through the same intent path, and the monitor is injected, so
     * a Wi-Fi→cellular flip is a scripted timeline event under `runTest` rather than a real radio.
     *
     * The production monitor is `webrtc-ice`'s `systemNetworkMonitor()` — a `getifaddrs` /
     * `NetworkInterface` poll on every non-browser target — and it hands back a **sealed** result, so a
     * platform that cannot see interfaces at all says so instead of handing you a monitor that never fires.
     */
    public class OnNetworkChange(
        public val monitor: NetworkMonitor,
    ) : IceRestartPolicy {
        override fun equals(other: Any?): Boolean = other is OnNetworkChange && other.monitor == monitor

        override fun hashCode(): Int = monitor.hashCode()

        override fun toString(): String = "OnNetworkChange(monitor=$monitor)"
    }
}

/**
 * Static configuration for a [NativePeerConnection] (W3C `RTCConfiguration`, the subset we honor).
 *
 * The local `a=fingerprint` is deliberately **not** here: certificate identity belongs to the DTLS
 * certificate each connection makes for itself, so advertising a digest
 * other than the one we present is unrepresentable rather than merely discouraged (DESIGN §4).
 *
 * Options are changed one at a time, from [Default]:
 * ```
 * PeerConnectionConfig.Default.withSctp(sctp).withIceRestartPolicy(policy)
 * ```
 */
public class PeerConnectionConfig private constructor(
    public val iceConfig: IceConfig,
    public val sctpConfig: SctpConfig,
    /**
     * The media id of the **data-channel** `m=application` section (RFC 8829 §5.2.1).
     *
     * Named for its section rather than being the bare `mid`: a session has one mid *per* m-section, so
     * once Phase 2 adds `m=audio`/`m=video` an unqualified `mid` on the session config would be
     * ambiguous about which section it identifies. It is the data channel's, and always was.
     */
    public val dataChannelMid: Mid,
    /**
     * Resolves a peer's `<uuid>.local` mDNS host candidate (RFC 8838 privacy) to an address before a
     * connectivity check is sent to it. The `commonMain` default is a **no-op** — it resolves nothing, so
     * a `.local` candidate is simply dropped (the safe prior behaviour, and correct where no multicast
     * responder exists). Tests inject a deterministic stub. Never a hardwired `224.0.0.251` socket in the
     * session core.
     *
     * On a platform that ships one, build a real endpoint with `MdnsEndpoint(scope, network)` and pass it
     * through [withMulticastMdns], which wires this **and** [mdnsAdvertising] from the same object.
     *
     * (This KDoc used to say "Platform `peerConnectionSupport()` factories inject a real multicast
     * resolver". They do not, and never did: `peerConnectionSupport()` returns the marker
     * [PeerConnectionSupport.Native] on every non-browser target and builds no config at all. Corrected
     * rather than deleted, because webrtc#100 was written on top of that sentence — see the issue.)
     */
    public val mdnsResolver: MdnsResolver,
    /**
     * How long [RtcPeerConnection.close] lets an ESTABLISHED SCTP association finish its graceful shutdown
     * (RFC 4960 §9.2 SHUTDOWN → SHUTDOWN-ACK → SHUTDOWN-COMPLETE) before the ICE transport underneath it is
     * torn down. Without the wait the SHUTDOWN chunk is merely *queued* on the drive loop while `close()`
     * shuts the socket, so the peer sees the association simply vanish — indistinguishable from a crash —
     * instead of a clean close (W3C `close()` and every browser send it).
     *
     * A watchdog on observable state, not a budget: the wait ends the instant the association reports
     * Closed, and is skipped entirely when there is nothing established to shut down. Set it to
     * [Duration.ZERO] for an immediate teardown.
     */
    public val gracefulShutdownTimeout: Duration,
    /**
     * Whether the session restarts ICE on its own when the network moves under it (RFC 8445 §9).
     * Defaults to [IceRestartPolicy.Manual] — the browser's behaviour, and still the default now that a
     * production monitor exists: an automatic restart is a *renegotiation*, which only the app's
     * signaling channel can carry, so switching it on silently would change what a session asks of its
     * consumer. Opt in with the platform monitor, whose sealed result also tells you when there is none:
     * ```
     * val support = systemNetworkMonitor()
     * val policy = when (support) {
     *     is NetworkMonitorSupport.Available   -> IceRestartPolicy.OnNetworkChange(support.monitor)
     *     is NetworkMonitorSupport.Unavailable -> IceRestartPolicy.Manual   // and log support.reason
     * }
     * // Degraded still works, just on a timer — and on Android the reason is usually actionable.
     * if (support is NetworkMonitorSupport.Degraded) log("network changes are polled: ${support.reason}")
     * ```
     */
    public val iceRestartPolicy: IceRestartPolicy,
    /**
     * Whether trickled candidates carry their ICE generation (RFC 8838 §3.1). Defaults to
     * [TrickleGenerationPolicy.Tagged].
     */
    public val trickleGeneration: TrickleGenerationPolicy,
    /**
     * Whether this session hides its own host addresses behind `<uuid>.local` names (RFC 8828 privacy).
     * Defaults to [MdnsAdvertisePolicy.Disabled] — see that type for why the default cannot be anything
     * else in `commonMain`, and how a platform consumer turns it on in one line.
     */
    public val mdnsAdvertising: MdnsAdvertisePolicy,
) {
    public fun withIce(iceConfig: IceConfig): PeerConnectionConfig = with(iceConfig = iceConfig)

    public fun withSctp(sctpConfig: SctpConfig): PeerConnectionConfig = with(sctpConfig = sctpConfig)

    public fun withDataChannelMid(dataChannelMid: Mid): PeerConnectionConfig = with(dataChannelMid = dataChannelMid)

    public fun withMdnsResolver(mdnsResolver: MdnsResolver): PeerConnectionConfig = with(mdnsResolver = mdnsResolver)

    public fun withGracefulShutdownTimeout(gracefulShutdownTimeout: Duration): PeerConnectionConfig =
        with(gracefulShutdownTimeout = gracefulShutdownTimeout)

    public fun withIceRestartPolicy(iceRestartPolicy: IceRestartPolicy): PeerConnectionConfig = with(iceRestartPolicy = iceRestartPolicy)

    public fun withTrickleGeneration(trickleGeneration: TrickleGenerationPolicy): PeerConnectionConfig =
        with(trickleGeneration = trickleGeneration)

    public fun withMdnsAdvertising(mdnsAdvertising: MdnsAdvertisePolicy): PeerConnectionConfig = with(mdnsAdvertising = mdnsAdvertising)

    private fun with(
        iceConfig: IceConfig = this.iceConfig,
        sctpConfig: SctpConfig = this.sctpConfig,
        dataChannelMid: Mid = this.dataChannelMid,
        mdnsResolver: MdnsResolver = this.mdnsResolver,
        gracefulShutdownTimeout: Duration = this.gracefulShutdownTimeout,
        iceRestartPolicy: IceRestartPolicy = this.iceRestartPolicy,
        trickleGeneration: TrickleGenerationPolicy = this.trickleGeneration,
        mdnsAdvertising: MdnsAdvertisePolicy = this.mdnsAdvertising,
    ): PeerConnectionConfig =
        PeerConnectionConfig(
            iceConfig,
            sctpConfig,
            dataChannelMid,
            mdnsResolver,
            gracefulShutdownTimeout,
            iceRestartPolicy,
            trickleGeneration,
            mdnsAdvertising,
        )

    public companion object {
        /** What each option is unless it is changed; see the option. */
        public val Default: PeerConnectionConfig =
            PeerConnectionConfig(
                iceConfig = IceConfig(),
                sctpConfig = SctpConfig(),
                dataChannelMid = Mid("0"),
                mdnsResolver = MdnsResolver { MdnsResolution.Unresolved },
                gracefulShutdownTimeout = 2.seconds,
                iceRestartPolicy = IceRestartPolicy.Manual,
                trickleGeneration = TrickleGenerationPolicy.Tagged,
                mdnsAdvertising = MdnsAdvertisePolicy.Disabled,
            )
    }
}

/**
 * Whether this session publishes `<uuid>.local` names in place of its own host addresses (RFC 8828), and —
 * when it does — who answers the peer's queries for them.
 *
 * A browser obfuscates its host candidates precisely so the signaling server, and anyone else who sees the
 * SDP, learns nothing about the private network. Without this a page using this library is strictly less
 * private on the wire than the same page using `RTCPeerConnection`, which is the wrong direction for a
 * stack whose whole point is to be the drop-in.
 *
 * One knob, not two, and it carries the responder rather than sitting beside it: a name is only worth
 * publishing if something is listening for it, so "advertise, but nothing answers" — which would cost the
 * peer the candidate outright — is unrepresentable instead of merely discouraged.
 *
 * **Why the default is [Disabled].** `PeerConnectionConfig` is `commonMain`, which includes the browser
 * targets, and `commonMain` cannot construct a multicast responder. A default of "advertise" would
 * therefore have to mean "advertise with nobody answering", which is worse than publishing the address: the
 * peer resolves nothing and simply loses the host candidate. On every target that *has* a responder,
 * turning it on is one call — `withMdnsAdvertising(MdnsAdvertisePolicy.Advertise(MdnsEndpoint(scope, network)))`
 * — and the same field is the opt-out the issue asks for, for a consumer on a trusted LAN who does not want
 * the extra resolution round trip, or for a deterministic lane that must assert on a literal address.
 */
public sealed interface MdnsAdvertisePolicy {
    /** Publish host candidates with their literal addresses. The behaviour before #88, and the default. */
    public data object Disabled : MdnsAdvertisePolicy

    /**
     * Publish a `<uuid>.local` name for each host candidate, minted and answered by [advertiser].
     *
     * A host address [advertiser] can give no name is not published at all: its candidate is left out and reported as
     * [SessionDiagnostic.CandidateUnavailable]. Publishing plain addresses is [Disabled], and only that.
     *
     * It also redacts the `raddr` of every reflexive and relayed candidate to the unspecified address
     * (`0.0.0.0` / `::`, port 0) — exactly what Chrome emits. Without that the feature would be theatre:
     * a server-reflexive candidate's related address *is* the host address the name exists to hide, sitting
     * in the clear two fields further along the very same line.
     */
    public class Advertise(
        public val advertiser: MdnsAdvertiser,
    ) : MdnsAdvertisePolicy {
        override fun equals(other: Any?): Boolean = other is Advertise && other.advertiser == advertiser

        override fun hashCode(): Int = advertiser.hashCode()

        override fun toString(): String = "Advertise(advertiser=$advertiser)"
    }
}

/**
 * Whether this session speaks RFC 8838 §3.1's generation tag on trickled candidates — in **both**
 * directions, because reading a tag we never write and writing one we never read are each half a
 * protocol, and a deployment that has to turn one off has to turn the other off with it.
 *
 * One knob rather than two because there is exactly one question behind it: *is the `ufrag` on a
 * candidate line to be trusted here?* If a peer is found that stamps a `ufrag` disagreeing with its own
 * `a=ice-ufrag`, every candidate it trickles would be held for a generation that never arrives — and the
 * remedy is to stop believing tags on that link, not to keep emitting our own into the void.
 */
public sealed interface TrickleGenerationPolicy {
    /**
     * Stamp the local ICE generation's ufrag on every candidate we trickle, and honour the one a peer
     * sends (on the line, or beside it via [RtcPeerConnection.addIceCandidate]). The default: it is what
     * libwebrtc has done for years, the extension attribute is ignorable by grammar (RFC 8839 §5.1), and
     * it is the only thing that makes a candidate crossing an ICE restart placeable rather than guessable.
     */
    public data object Tagged : TrickleGenerationPolicy

    /**
     * Emit bare candidate lines and ignore any tag that arrives — pre-#70 behaviour exactly, kept as the
     * one-line escape hatch for a peer whose tags cannot be trusted. Untagged candidates are applied to
     * whichever generation is current, so a restart falls back on in-order signaling plus peer-reflexive
     * learning (RFC 8445 §7.3.1.3), which is what it relied on before.
     */
    public data object Untagged : TrickleGenerationPolicy
}

/**
 * Opt-in marker for IMPLEMENTING [RtcPeerConnection] outside this library.
 *
 * Sealing would be the natural expression of "we own every implementation", and every implementation
 * really is ours — but Kotlin treats each multiplatform source set as its own module, so a `commonMain`
 * sealed interface cannot be implemented by `BrowserPeerConnection` in `jsMain`. This marker is the
 * equivalent that does work across source sets: nobody implements the interface by accident, and anyone
 * who opts in has accepted that Phase 2 adds members to it (media: `addTrack`, incoming tracks,
 * transceivers). USING an RtcPeerConnection needs no opt-in — only implementing one does.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "Implementing RtcPeerConnection outside com.ditchoom:webrtc is not a stable contract: Phase 2 " +
            "(media) adds members to it, which will break external implementations. Prefer wrapping an " +
            "existing implementation, or the harnesses in webrtc-testsuite.",
)
public annotation class ExternalRtcPeerConnectionImplementation

/**
 * The consumer session API (ARCHITECTURE §3.1) — a **Layer-2 session** (`establish` is signaling-shaped, not
 * host:port-shaped, so WebRTC is only ever a session type, never a `Transport.connect`). It is
 * transport-agnostic by shape: a data channel *is* a buffer-flow [Connection]<[ReadBuffer]>
 * ([createDataChannel] / [incomingDataChannels]), so any `StreamMux`-style consumer code runs over it
 * unchanged (DESIGN §7).
 *
 * Descriptions and candidates cross as **SDP text / `candidate:` lines** — the exact currency a browser
 * `RTCPeerConnection` and the SDP wire speak — so the same interface backs both the native stack
 * ([NativePeerConnection]) and the browser delegate, and the app ships them over *its* signaling. Every
 * failure surfaces as [PeerConnectionState.Failed] with a typed [PeerConnectionFailureReason] and, where
 * thrown, a [WebRtcException] in socket's `SocketException` vocabulary (ARCHITECTURE §3.1).
 */

@SubclassOptInRequired(ExternalRtcPeerConnectionImplementation::class)
public interface RtcPeerConnection {
    /** The connection lifecycle (W3C `connectionState`). */
    public val connectionState: StateFlow<PeerConnectionState>

    /** The JSEP signaling state (W3C `signalingState`, RFC 8829 §3.5.1). */
    public val signalingState: StateFlow<SignalingState>

    /**
     * The same state together with the descriptions there are in it (W3C `currentLocalDescription`, `pendingRemoteDescription` and their
     * like). They are as they were applied: candidates that are gathered or trickled later are not written into them.
     */
    public val negotiation: StateFlow<Negotiation>

    /** Local ICE candidates as they are gathered, as `candidate:` lines to trickle to the peer (onicecandidate). */
    public val localIceCandidates: Flow<String>

    /** Data channels the peer opened (W3C `ondatachannel`). */
    public val incomingDataChannels: Flow<Connection<DataChannelPayload>>

    /**
     * Fires when the session needs the app to run a new offer/answer round (W3C `negotiationneeded`).
     *
     * A session cannot renegotiate on its own — it does not own the signaling channel — so anything that
     * makes renegotiation necessary has to be *told* to the app or it simply never happens. Today that is
     * [restartIce] and an [IceRestartPolicy.OnNetworkChange] detecting the selected pair's interface going
     * away; without this the automatic policy would record an intent into a field nobody reads.
     *
     * Conflated: what matters is that a round is owed, not how many times it became owed.
     */
    public val renegotiationNeeded: Flow<Unit>

    /**
     * Non-fatal observations the session would otherwise drop on the floor (webrtc#106) — see
     * [SessionDiagnostic] for why these are not [PeerConnectionState]s.
     *
     * **Lossy on purpose.** Emission never suspends and never blocks: a slow or absent collector loses
     * the oldest diagnostics rather than back-pressuring the ICE loop that produced them. A diagnostic
     * channel that can stall the session it describes is worse than none, and the failures it reports
     * are ones the session has already survived.
     *
     * **Buffered from construction, and delivered to one collector.** Diagnostics accumulate whether or
     * not anyone is listening, so a caller that starts collecting after `setLocalDescription` still sees
     * what happened during start-up — which matters because
     * [SessionDiagnostic.NetworkWatcherStopped] is emitted from inside the first ICE start, a race no
     * caller can reliably win. The cost is that this is a hand-off, not a broadcast: a second collector
     * competes with the first rather than seeing a copy. Fan out in your own code if you need that.
     *
     * Defaults to empty, which is the honest answer for a delegating implementation: a browser's
     * `RTCPeerConnection` owns its own restarts and candidate filtering, so this session has nothing it
     * observed to report.
     */
    public val diagnostics: Flow<SessionDiagnostic> get() = emptyFlow()

    /** Open a data channel (RFC 8832). Returns immediately; the channel becomes live once SCTP is up. */
    public suspend fun createDataChannel(config: DataChannelConfig = DataChannelConfig()): Connection<DataChannelPayload>

    /**
     * Writes an SDP offer (RFC 9429 §4.1.8) and changes nothing: no address is opened and nothing is gathered until it is passed to
     * [setLocalDescription]. One that is not used needs no undoing. In stable and have-local-offer only.
     *
     * [setLocalDescription] without an argument does both in one step. This one is for an application that has to see the text first.
     *
     * Like every call that needs a live session, throws [IllegalStateException] on a closed one (W3C `InvalidStateError`); the native
     * stack's is a [JsepStateException] that names [SessionClosed][com.ditchoom.webrtc.sdp.JsepError.SessionClosed].
     */
    public suspend fun createOffer(): Description.Offer

    /** Writes an SDP answer to the applied remote offer and changes nothing, as [createOffer]. In have-remote-offer and have-local-pranswer only. */
    public suspend fun createAnswer(): Description.Answer

    /**
     * Writes the description this state asks for and applies it, in one step that nothing comes between: an answer when the peer's offer
     * waits for one, else an offer. What it returns goes to the peer.
     *
     * ```
     * pc.setRemoteDescription(offer)
     * signaling.send(pc.setLocalDescription())
     * ```
     *
     * Throws [IllegalStateException] when there is nothing to offer or to answer: on a closed connection, and while the peer's final answer
     * is missing.
     */
    public suspend fun setLocalDescription(): Description

    /**
     * Applies what the last [createOffer] or [createAnswer] wrote; the session or the ICE generation in it begins here. The text must not
     * have been changed (RFC 9429 §5.4).
     *
     * Throws [IllegalStateException] on an illegal offer/answer transition and for any other text (W3C `InvalidStateError` and
     * `InvalidModificationError`): signaling-API misuse, distinct from a transport [WebRtcException].
     */
    public suspend fun setLocalDescription(description: Description)

    /**
     * Apply a remote description. An offer is kept until the answer to it is applied; an answer, a provisional one too, starts the
     * session. An offer that meets our own unanswered one rolls ours back first (W3C "perfect negotiation": the impolite side simply does
     * not apply it), which [diagnostics] reports.
     *
     * Throws [IllegalStateException] on an illegal offer/answer transition and [IllegalArgumentException] for a text that is not SDP or does
     * not answer our offer. Then nothing has changed.
     */
    public suspend fun setRemoteDescription(description: Description)

    /**
     * Takes back exactly what the pending offer began, whichever side made it, and returns to stable (W3C: a description of type
     * `rollback`). In have-local-offer and have-remote-offer only: after a provisional answer the session has begun.
     */
    public suspend fun rollback()

    /**
     * Add a trickled remote `candidate:` line (RFC 8838) belonging to the ICE generation named by
     * [generation] (RFC 8838 §3.1). A malformed line is ignored.
     *
     * [generation] is this API's [`usernameFragment`][CandidateGeneration.Tagged]: the W3C
     * `RTCIceCandidateInit` carries the ufrag beside the line for exactly this reason, and a browser
     * backend forwards it there verbatim. Passing [CandidateGeneration.Untagged] — what the single-argument
     * overload does — falls back to whatever the line itself carries (libwebrtc has stamped a `ufrag`
     * extension attribute on its candidate lines for years), and if the line carries none either, the
     * candidate is applied to the current generation exactly as it always was.
     *
     * Naming the generation is what lets a candidate that crosses an ICE restart on the wire be *routed*
     * rather than guessed at: one for a superseded generation is discarded on purpose, and one for a
     * generation whose offer has not arrived yet is held until it does, instead of being applied to the
     * outgoing generation and lost with it.
     */
    public suspend fun addIceCandidate(
        candidate: String,
        generation: CandidateGeneration,
    )

    /**
     * Add a trickled remote `candidate:` line whose ICE generation is whatever the line itself says
     * (RFC 8838 §3.1), or the current one if it says nothing — the shape every peer that predates the tag
     * uses, and the behaviour this API has always had.
     */
    public suspend fun addIceCandidate(candidate: String): Unit = addIceCandidate(candidate, CandidateGeneration.Untagged)

    /**
     * Request an ICE restart (W3C `restartIce()`, RFC 8445 §9). Records the intent; the **next**
     * [createOffer] carries fresh ICE credentials and re-gathered candidates. Deferred rather than
     * immediate so the native stack and the browser delegate mean the same thing by the same name.
     *
     * The session survives it: DTLS and SCTP are untouched, every open data channel stays open, and data
     * keeps flowing on the existing pair while the new one converges — the session state passes through
     * [PeerConnectionState.Restarting] and back to [PeerConnectionState.Connected] on the new pair.
     *
     * **It is also the way back from a lost path.** RFC 7675 §5.1 says of revoked consent that *"a new
     * session, or an ICE restart, is needed"*, and this is that restart: called on a session sitting in
     * [PeerConnectionState.Failed] with an [PeerConnectionFailureReason.Ice] cause, it re-runs
     * establishment on the new generation — through [PeerConnectionState.Connecting], since there is no
     * surviving pair to ride — and **the association comes with it**. RFC 8842 §5.5: a restart
     * renegotiates ICE and nothing else, so DTLS is not re-handshaken, SCTP is not rebuilt, and every open
     * data channel keeps its stream id and its state. The consumer does not build a new peer connection.
     *
     * A failure a fresh candidate pair cannot mend — the DTLS handshake or its RFC 8122 fingerprint check,
     * the SCTP association, a cause this backend cannot name — stays [PeerConnectionState.Failed] with the
     * cause it already had. The ICE generation is still swapped (the offer must not claim a restart it did
     * not perform), but the session does not come back.
     */
    public suspend fun restartIce()

    /**
     * Ends the connection and gives everything back: the peer is told, within [PeerConnectionConfig.gracefulShutdownTimeout]. It does so
     * also for a caller that has been cancelled, so `finally { close() }` is enough. A second call does nothing.
     */
    public suspend fun close()
}

/**
 * Turns on RFC 8828 names in both directions, from one [endpoint]: this session's host addresses are published as names it answers
 * for, and the peer's names are resolved. One object for both, because two would mean two ends on the group and two sets of names,
 * which tells an observer that they belong to one host.
 */
public fun PeerConnectionConfig.withMulticastMdns(endpoint: MdnsEndpoint): PeerConnectionConfig =
    withMdnsResolver(endpoint).withMdnsAdvertising(MdnsAdvertisePolicy.Advertise(endpoint))

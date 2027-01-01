package com.ditchoom.webrtc

import com.ditchoom.address.AroundVpn
import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.MdnsAdvertiser
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.MdnsResolution
import com.ditchoom.webrtc.ice.MdnsResolver
import com.ditchoom.webrtc.ice.MdnsUnresolvedReason
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.SecondRoute
import com.ditchoom.webrtc.ice.WEBRTC_AROUND_VPN
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sdp.Mid
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * When a connection asks for an ICE restart by itself (RFC 8445 section 9). It asks through [PeerConnection.negotiationNeeded] and no more:
 * a restart takes an exchange of descriptions, and only the application can carry one. So one that does not follow `negotiationNeeded` gets
 * nothing from any case but [Manual].
 */
public sealed interface IceRestartPolicy {
    /**
     * Only [PeerConnection.restartIce] asks. It is what a server wants: the client is the one whose network changes, and a client
     * that has gone would be asked in vain.
     */
    public data object Manual : IceRestartPolicy

    /**
     * The default: [OnNetworkChange] with the [monitor of this platform][com.ditchoom.webrtc.ice.systemNetworkMonitor] where it has one, and [Manual]
     * where it has none and for the connections of [WebRtcSockets.On], which are a server's.
     *
     * To ask is all it does. [PeerConnection.negotiationNeeded] says [NegotiationNeed.Needed], and the application makes the offer and carries it to the
     * peer as it did the first one. **An application that has no way to its peer any more, or does not look, loses nothing by that**: no socket
     * is closed and nothing is sent for it, the connection stays [Connected][PeerConnectionState.Connected] on the path it has as long as that works, and
     * is [Lost][PeerConnectionState.Lost] and [Failed][PeerConnectionState.Failed] at the times it would be with [Manual].
     *
     * A restart is needed until the peer has answered one. So an application that takes its offer back is asked again at once, and while its signalling is
     * down it waits before it offers again. An answer does not say which offer it is for: one that comes after its offer was taken back is not to be applied
     * to the next offer.
     */
    public data object Automatic : IceRestartPolicy

    /**
     * Asks as soon as the path is [lost][PeerConnectionState.Lost], and again when a restart has ended without one: after a quarter of a second, a half, one
     * second and so on up to 30, or up to half as long, until the path has been lost for [WebRtcConfig.lostPathPatience]. These are the waits of every
     * session of the socket library that dials again. A restart looks for the path for 39.5 seconds before it ends. For an application whose users move but which watches no network:
     * it takes until consent has expired, half a minute, to be noticed.
     */
    public data object OnLostPath : IceRestartPolicy

    /**
     * What an application on a phone wants: asks as soon as the address the connection uses is gone from this host and there is another one,
     * as [monitor] tells it. Without any address it waits for one. When the path is lost it asks as [OnLostPath] does. It also asks when the system
     * goes over to another network and leaves the one the connection uses, where the system says so (Android, Apple): a phone on its Wi-Fi again
     * keeps mobile for two seconds only. Data goes on over the old network until the new one has answered.
     *
     * An address that comes beside the ones there are is told to the peer as well: at once while the connection still looks for its path, and by a
     * restart after that (RFC 8838 section 13). A connection that works stays on its network meanwhile and afterwards, and addresses that come again and
     * again are asked for less and less, 30 seconds apart in the end. An address that goes takes its sockets with it, but never the one in use.
     *
     * [systemNetworkMonitor][com.ditchoom.webrtc.ice.systemNetworkMonitor] is the monitor of this platform, or says why it has none.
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
@InternalWebRtcApi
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
     * a `.local` candidate is not used and [SessionDiagnostic.NameUnresolved] says so. Tests inject a deterministic stub. Never a hardwired
     * `224.0.0.251` socket in the session core.
     *
     * On a platform that ships one, build a real endpoint with `MdnsEndpoint(scope, network)` and pass it
     * through [withMulticastMdns], which wires this **and** [mdnsAdvertising] from the same object.
     */
    public val mdnsResolver: MdnsResolver,
    /**
     * How long [PeerConnection.close] lets an ESTABLISHED SCTP association finish its graceful shutdown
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
    /** [WebRtcConfig.lostPathPatience]. */
    public val lostPathPatience: Duration,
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
    /** [OwnStackConfig.secondRoute]. */
    public val secondRoute: SecondRoute,
    /** [OwnStackConfig.aroundVpn]. */
    public val aroundVpn: AroundVpn,
) {
    public fun withIce(iceConfig: IceConfig): PeerConnectionConfig = with(iceConfig = iceConfig)

    public fun withSctp(sctpConfig: SctpConfig): PeerConnectionConfig = with(sctpConfig = sctpConfig)

    public fun withDataChannelMid(dataChannelMid: Mid): PeerConnectionConfig = with(dataChannelMid = dataChannelMid)

    public fun withMdnsResolver(mdnsResolver: MdnsResolver): PeerConnectionConfig = with(mdnsResolver = mdnsResolver)

    public fun withGracefulShutdownTimeout(gracefulShutdownTimeout: Duration): PeerConnectionConfig =
        with(gracefulShutdownTimeout = gracefulShutdownTimeout)

    public fun withIceRestartPolicy(iceRestartPolicy: IceRestartPolicy): PeerConnectionConfig = with(iceRestartPolicy = iceRestartPolicy)

    public fun withLostPathPatience(lostPathPatience: Duration): PeerConnectionConfig = with(lostPathPatience = lostPathPatience)

    public fun withTrickleGeneration(trickleGeneration: TrickleGenerationPolicy): PeerConnectionConfig =
        with(trickleGeneration = trickleGeneration)

    public fun withMdnsAdvertising(mdnsAdvertising: MdnsAdvertisePolicy): PeerConnectionConfig = with(mdnsAdvertising = mdnsAdvertising)

    public fun withSecondRoute(secondRoute: SecondRoute): PeerConnectionConfig = with(secondRoute = secondRoute)

    public fun withAroundVpn(aroundVpn: AroundVpn): PeerConnectionConfig = with(aroundVpn = aroundVpn)

    private fun with(
        iceConfig: IceConfig = this.iceConfig,
        sctpConfig: SctpConfig = this.sctpConfig,
        dataChannelMid: Mid = this.dataChannelMid,
        mdnsResolver: MdnsResolver = this.mdnsResolver,
        gracefulShutdownTimeout: Duration = this.gracefulShutdownTimeout,
        iceRestartPolicy: IceRestartPolicy = this.iceRestartPolicy,
        lostPathPatience: Duration = this.lostPathPatience,
        trickleGeneration: TrickleGenerationPolicy = this.trickleGeneration,
        mdnsAdvertising: MdnsAdvertisePolicy = this.mdnsAdvertising,
        secondRoute: SecondRoute = this.secondRoute,
        aroundVpn: AroundVpn = this.aroundVpn,
    ): PeerConnectionConfig =
        PeerConnectionConfig(
            iceConfig,
            sctpConfig,
            dataChannelMid,
            mdnsResolver,
            gracefulShutdownTimeout,
            iceRestartPolicy,
            lostPathPatience,
            trickleGeneration,
            mdnsAdvertising,
            secondRoute,
            aroundVpn,
        )

    @InternalWebRtcApi
    public companion object {
        /** What each option is unless it is changed; see the option. */
        public val Default: PeerConnectionConfig =
            PeerConnectionConfig(
                iceConfig = IceConfig(),
                sctpConfig = SctpConfig(),
                dataChannelMid = Mid("0"),
                mdnsResolver = MdnsResolver { MdnsResolution.Unresolved(MdnsUnresolvedReason.NoResolver) },
                gracefulShutdownTimeout = 2.seconds,
                iceRestartPolicy = IceRestartPolicy.Manual,
                lostPathPatience = WebRtcConfig.LOST_PATH_PATIENCE,
                trickleGeneration = TrickleGenerationPolicy.Tagged,
                mdnsAdvertising = MdnsAdvertisePolicy.Disabled,
                secondRoute = SecondRoute.Ready,
                aroundVpn = WEBRTC_AROUND_VPN,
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
@InternalWebRtcApi
public sealed interface MdnsAdvertisePolicy {
    /** Publish host candidates with their literal addresses. The behaviour before #88, and the default. */
    @InternalWebRtcApi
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
    @InternalWebRtcApi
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
@InternalWebRtcApi
public sealed interface TrickleGenerationPolicy {
    /**
     * Stamp the local ICE generation's ufrag on every candidate we trickle, and honour the one a peer
     * sends (on the line, or beside it via [PeerConnection.addIceCandidate]). The default: it is what
     * libwebrtc has done for years, the extension attribute is ignorable by grammar (RFC 8839 §5.1), and
     * it is the only thing that makes a candidate crossing an ICE restart placeable rather than guessable.
     */
    @InternalWebRtcApi
    public data object Tagged : TrickleGenerationPolicy

    /**
     * Emit bare candidate lines and ignore any tag that arrives — pre-#70 behaviour exactly, kept as the
     * one-line escape hatch for a peer whose tags cannot be trusted. Untagged candidates are applied to
     * whichever generation is current, so a restart falls back on in-order signaling plus peer-reflexive
     * learning (RFC 8445 §7.3.1.3), which is what it relied on before.
     */
    @InternalWebRtcApi
    public data object Untagged : TrickleGenerationPolicy
}

/**
 * Opt-in marker for IMPLEMENTING [PeerConnection] outside this library.
 *
 * Sealing would be the natural expression of "we own every implementation", and every implementation
 * really is ours — but Kotlin treats each multiplatform source set as its own module, so a `commonMain`
 * sealed interface cannot be implemented by `BrowserPeerConnection` in `jsMain`. This marker is the
 * equivalent that does work across source sets: nobody implements the interface by accident, and anyone
 * who opts in has accepted that Phase 2 adds members to it (media: `addTrack`, incoming tracks,
 * transceivers). USING an PeerConnection needs no opt-in — only implementing one does.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "Implementing PeerConnection outside com.ditchoom:webrtc is not a stable contract: Phase 2 " +
            "(media) adds members to it, which will break external implementations. Prefer wrapping an " +
            "existing implementation, or the harnesses in webrtc-testsuite.",
)
public annotation class ExternalPeerConnectionImplementation

/**
 * One connection to one peer (W3C `RTCPeerConnection`), from [WebRtc.peerConnection]: this library's own stack, or the page's in a browser.
 *
 * Descriptions and candidates are texts that the application carries to the peer and back, by whatever it has for that. What happens to the
 * connection is in [connectionState], and whether it wants an exchange of descriptions in [negotiationNeeded].
 *
 * **In a browser** some of this is the browser's to decide: [diagnostics] is empty, [SelectedPath] is [SelectedPath.Opaque], a session whose
 * path has stopped working is [PeerConnectionState.NotAnswering] when the browser says so and until it gives it up, and every failure to find one is
 * [PeerConnectionFailureReason.BrowserFailed]. A browser has no event for the peer's close: [PeerConnectionState.Closed] by [Side.Peer] is told
 * when a data channel ends of it, and not at all without one.
 *
 * **Cancellation.** A call that is cancelled while it waits for its turn has done nothing. One that has begun goes to its end and returns its
 * value, as [DataChannel.send] does: a description that was applied is never kept from the caller. In a browser the promise of a call cannot be
 * taken back; there, too, the call waits for it and returns what it says.
 */
@SubclassOptInRequired(ExternalPeerConnectionImplementation::class)
public interface PeerConnection {
    /** The connection lifecycle (W3C `connectionState`). */
    public val connectionState: StateFlow<PeerConnectionState>

    /**
     * The signaling state (W3C `signalingState`, in [Negotiation.state]) together with the descriptions there are in it (W3C `currentLocalDescription`, `pendingRemoteDescription` and their
     * like). They are as they were applied: candidates that are gathered or trickled later are not written into them.
     */
    public val negotiation: StateFlow<Negotiation>

    /**
     * What this side trickles to the peer (W3C `onicecandidate`): each candidate as it is gathered, and the end of them, once per ICE
     * generation. Whoever cannot trickle calls [setLocalDescriptionWithCandidates].
     *
     * ```
     * scope.launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }
     * ```
     *
     * Each goes to one receiver and is kept until somebody takes it, so reading late misses nothing; two receivers share them out. It is
     * closed when the connection is over, and then the loop ends.
     */
    public val localIceCandidates: ReceiveChannel<IceTrickle>

    /** Data channels the peer opened (W3C `ondatachannel`). Each goes to one receiver, as in [localIceCandidates]. */
    public val incomingDataChannels: ReceiveChannel<DataChannel>

    /**
     * The largest data-channel message the peer will accept, as read from the `a=max-message-size`
     * (RFC 8841 §6) of the **data-channel section** of the last remote description applied — never from
     * whichever section happened to be first (see RFC 8843).
     *
     * A `StateFlow` rather than a value because it genuinely has a lifetime: it is
     * [PeerMessageLimit.NotYetNegotiated] until a remote description lands, and a renegotiation may
     * restate it. Published because an application that batches has to size its messages against it, and
     * the alternative — discovering the ceiling by having a send refused — is a worse way to learn a
     * number the peer wrote down in the offer.
     *
     * It stays [PeerMessageLimit.NotYetNegotiated] for a remote description carrying no data-channel
     * section at all. That is not the same as a section that omitted the attribute (which is
     * [PeerMessageLimit.AssumedDefault], RFC 8831 §6.6): a default is a default *of* an association, and
     * a description with no `m=application` is not negotiating one.
     */
    public val peerMessageLimit: StateFlow<PeerMessageLimit>

    /** Whether the application has to run an offer/answer round, and why (W3C `negotiationneeded`). */
    public val negotiationNeeded: StateFlow<NegotiationNeed>

    /**
     * Non-fatal observations the session would otherwise drop on the floor (webrtc#106) — see
     * [SessionDiagnostic] for why these are not [PeerConnectionState]s.
     *
     * Any number may collect it, each at its own pace, and none can hold up the session. A new collector gets the last 64 first, those
     * from before it came too. One that falls behind by more than that is told how many it has missed ([SessionDiagnostic.Missed]).
     *
     * Like every [SharedFlow] it never completes: collect it in a coroutine that ends with whatever wants to know.
     *
     * A browser's connection has none: its `RTCPeerConnection` owns its own restarts and candidate filtering, so there is nothing this
     * library observed to report.
     */
    public val diagnostics: SharedFlow<SessionDiagnostic>

    /**
     * Opens a data channel (RFC 8832). It is handed out at once, before the connection is up and after, and opens when it can. A channel that
     * cannot be opened, because its id is taken for example, says so in [DataChannel.state] and to whoever sends or receives on it.
     */
    public suspend fun createDataChannel(config: DataChannelConfig): Outcome<DataChannel, ChannelNotCreated>

    /**
     * Writes an SDP offer (RFC 9429 §4.1.8) and changes nothing: no address is opened and nothing is gathered until it is passed to
     * [setLocalDescription]. One that is not used needs no undoing. In stable and have-local-offer only.
     *
     * [setLocalDescription] without an argument does both in one step. This one is for an application that has to see the text first.
     *
     * Every call that can fail answers [Ended] when the connection is over, with how it ended. Only [close] and [restartIce] do
     * nothing then, as in a browser.
     */
    public suspend fun createOffer(): Outcome<Description.Offer, NotWritten>

    /** Writes an SDP answer to the applied remote offer and changes nothing, as [createOffer]. In have-remote-offer and have-local-pranswer only. */
    public suspend fun createAnswer(): Outcome<Description.Answer, NotWritten>

    /**
     * Writes the description this state asks for and applies it, in one step that nothing comes between: an answer when the peer's offer
     * waits for one, else an offer. What it returns goes to the peer.
     *
     * ```
     * pc.setRemoteDescription(offer)
     * signaling.send(pc.setLocalDescription())
     * ```
     *
     * Fails with [Ended] on a closed connection, and with [WrongState] while there is nothing to offer or to answer, as while the peer's final answer is
     * missing.
     */
    public suspend fun setLocalDescription(): Outcome<Description, NotApplied>

    /**
     * [setLocalDescription] for signalling that carries one offer and one answer and nothing else: waits until the candidates have been gathered,
     * and returns the description with them in it.
     *
     * ```
     * val answer = http.post(pc.setLocalDescriptionWithCandidates().description)
     * pc.setRemoteDescription(answer)
     * ```
     *
     * The same candidates come through [localIceCandidates] as well, which an application may ignore. Trickling them connects sooner.
     *
     * @param patience how long to wait. A STUN or TURN server that does not answer would take half a minute. When it is over, or when the caller is
     *   cancelled, the description that was applied is returned with what there is, as [GatheredDescription.Partial].
     * Fails as [setLocalDescription] does, and with [Ended] when the connection ends while it waits.
     */
    public suspend fun setLocalDescriptionWithCandidates(patience: Duration = 5.seconds): Outcome<GatheredDescription, NotApplied>

    /**
     * Applies what the last [createOffer] or [createAnswer] wrote; the session or the ICE generation in it begins here. The text must not
     * have been changed (RFC 9429 §5.4).
     *
     * Fails with [WrongState] when this state takes no such description, and for any other text (W3C `InvalidStateError` and
     * `InvalidModificationError`). Then nothing has changed.
     */
    public suspend fun setLocalDescription(description: Description): Outcome<Unit, NotApplied>

    /**
     * Apply a remote description. An offer is kept until the answer to it is applied; an answer, a provisional one too, starts the
     * session. An offer that meets our own unanswered one rolls ours back first, which [diagnostics] reports. **One** side may do so: when both offer at
     * once and both apply what they hear, both have taken their own offer back and neither gets an answer. So one of the two ignores the other's
     * offer while its own is out (W3C "perfect negotiation"). The library's samples have that as a class, `PerfectNegotiation`.
     *
     * Fails with [UnusableDescription] for a text that is not SDP, that no session can come of, that does not answer our offer, or that this state
     * does not take. Then nothing has changed, and a session that is up goes on.
     */
    public suspend fun setRemoteDescription(description: Description): Outcome<Unit, RemoteNotApplied>

    /**
     * Takes back exactly what the pending offer began, whichever side made it, and returns to stable (W3C: a description of type
     * `rollback`). In have-local-offer and have-remote-offer only: after a provisional answer the session has begun.
     */
    public suspend fun rollback(): Outcome<Unit, NotApplied>

    /**
     * Gives the session what the peer trickled (RFC 8838). A line that cannot be read is ignored; so is one for a section that the data
     * channel's transport does not carry, and one for an ICE generation the peer has left, and [diagnostics] reports both.
     *
     * One that comes before its description is kept until that is applied, the newest 32 of them. A browser keeps those of a generation it
     * does not know yet as well, but refuses every candidate that comes before the first remote description.
     *
     * Fails with [Ended] when the connection is over. A line that cannot be read does not fail the call, in a browser too.
     */
    public suspend fun addIceCandidate(candidate: IceTrickle): Outcome<Unit, Ended>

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
     * session, or an ICE restart, is needed"*, and this is that restart: called on a session that is
     * [PeerConnectionState.Lost], it re-runs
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
     * Ends the connection and gives everything back. It does so also for a caller that has been cancelled, so `finally { close() }` is enough. A
     * second call does nothing.
     *
     * Call it also when the peer has ended the connection. Until then, messages that had arrived can still be read
     * ([DataChannel.receiveEach]), and they keep their memory; this gives back what is unread.
     *
     * What was sent still arrives and the peer is told, as far as [OwnStackConfig.gracefulShutdownTimeout] allows; this returns the same whether
     * that was enough or not. Whoever has to know closes the channel first and waits ([DataChannel.close]). A browser drops what has not left
     * yet, so there the wait is the only way.
     */
    public suspend fun close()
}

/**
 * Opens a data channel called [label] ([PeerConnection.createDataChannel]).
 *
 * ```
 * val chat = pc.createDataChannel("chat")
 * val positions = pc.createDataChannel("positions") {
 *     delivery = DeliveryOrder.Unordered
 *     reliability = Reliability.MaxRetransmits(0)
 * }
 * ```
 */
public suspend fun PeerConnection.createDataChannel(
    label: String = "",
    configure: DataChannelConfig.Builder.() -> Unit = {},
): Outcome<DataChannel, ChannelNotCreated> = createDataChannel(DataChannelConfig.Builder().apply(configure).build(label))

/**
 * Waits until the connection is up. Waiting for the state alone would wait for ever for one that has failed.
 *
 * A [lost][PeerConnectionState.Lost] path can come back, so it is waited for, and no longer than [WebRtcConfig.lostPathPatience]. A peer that
 * is never found takes half a minute to be lost and then that time; `withTimeout` is the way to give up sooner.
 *
 * Fails with [Ended] when the connection fails or ends instead, and the end says how.
 */
public suspend fun PeerConnection.awaitConnected(): Outcome<PeerConnectionState.Connected, Ended> =
    when (
        val state =
            connectionState.first {
                it is PeerConnectionState.Connected ||
                    it is PeerConnectionState.Failed ||
                    it is PeerConnectionState.Closed
            }
    ) {
        is PeerConnectionState.Connected -> Outcome.ok(state)
        else -> Outcome.failed(Ended(state.end()))
    }

/**
 * Turns on RFC 8828 names in both directions, from one [endpoint]: this session's host addresses are published as names it answers
 * for, and the peer's names are resolved. One object for both, because two would mean two ends on the group and two sets of names,
 * which tells an observer that they belong to one host.
 */
@InternalWebRtcApi
public fun PeerConnectionConfig.withMulticastMdns(endpoint: MdnsEndpoint): PeerConnectionConfig =
    withMdnsResolver(endpoint).withMdnsAdvertising(MdnsAdvertisePolicy.Advertise(endpoint))

package com.ditchoom.webrtc

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.SecondRoute
import com.ditchoom.webrtc.ice.WEBRTC_AROUND_VPN
import com.ditchoom.webrtc.ice.networkBuffer
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How the connections of a [WebRtc] are made. What is here works on every platform. What only a stack of this library's own can do is in
 * [ownStack]: a browser has its own settings for that and is not asked, and it is written there so that nothing is dropped in silence.
 */
public class WebRtcConfig private constructor(
    /**
     * `stun:` and `turn:` servers. On our own stack one that cannot be used (`turns:`, TURN over TCP, a `turn:` without a credential, a name that
     * does not resolve) is a [SessionDiagnostic.CandidateUnavailable], and the others are used.
     */
    public val iceServers: List<IceServer>,
    /** [CandidateOffer.RelayedOnly] tells the peer no address of this host at all. Everything goes through a TURN server, which is then required. */
    public val candidates: CandidateOffer,
    /**
     * How long a connection whose path is [lost][PeerConnectionState.Lost] may come back before it is over, as [PeerConnectionState.Failed], and
     * gives back what it holds. Each restart that is to bring it back has the whole time, and one that the peer does not answer is one restart
     * however many offers are made for it. Two minutes.
     *
     * A lift or a tunnel can take a minute, and the application has to reach its signalling again after it before a restart can bring the connection back. A
     * path is lost up to 30 seconds after it has died (RFC 7675), so a peer that is gone holds its connection for two and a half minutes. A server with many
     * clients that come and go may take less, and [Duration.ZERO] where they open a new connection anyway. What to show meanwhile is for the application:
     * [PeerConnectionState.NotAnswering] tells it within seconds. With [Duration.INFINITE] a peer that disappears holds its connection until the application closes it.
     */
    public val lostPathPatience: Duration,
    public val ownStack: OwnStackConfig,
) {
    public class Builder internal constructor() {
        /** @see WebRtcConfig.iceServers */
        public var iceServers: List<IceServer> = emptyList()

        /** @see WebRtcConfig.candidates */
        public var candidates: CandidateOffer = CandidateOffer.All

        /** @see WebRtcConfig.lostPathPatience */
        public var lostPathPatience: Duration = LOST_PATH_PATIENCE

        private val ownStack = OwnStackConfig.Builder()

        /** Settings for the platforms on which this library is the stack. A page's connections are the browser's, and these are not used there. */
        public fun ownStack(configure: OwnStackConfig.Builder.() -> Unit): Unit = ownStack.configure()

        internal fun build(): WebRtcConfig {
            require(!lostPathPatience.isNegative()) { "a lost path cannot be waited for $lostPathPatience" }
            return WebRtcConfig(iceServers, candidates, lostPathPatience, ownStack.build())
        }
    }

    internal companion object {
        val LOST_PATH_PATIENCE: Duration = 2.minutes
    }
}

/** What a browser decides by itself and this library's own stack asks the application: see [WebRtcConfig.Builder.ownStack]. */
public class OwnStackConfig private constructor(
    /** Where the connections have their UDP sockets: each its own, or all of them one port that the application has opened. */
    public val sockets: WebRtcSockets,
    /** What the peer learns of this host's addresses: the addresses, unless this says [HostNames.Published]. */
    public val hostNames: HostNames,
    /**
     * Memory for every layer. It must be memory the platform can send from, as [networkBuffer] is; a process that lives long passes a pool of
     * it. Whoever made it closes it, after the [WebRtc].
     */
    public val bufferFactory: BufferFactory,
    public val ice: IceConfig,
    public val sctp: SctpConfig,
    /** When a connection asks for an ICE restart by itself. */
    public val iceRestart: IceRestartPolicy,
    /**
     * Whether a connection may use a network beside a VPN. By default it may not, and then no address of such a network has a socket or is told to the peer or
     * to a server. A VPN that comes up during a call interrupts nothing: an offer is asked for at once, the data goes into the VPN as soon as a pair there
     * works, and until then, or if none does, it goes on where it is. An address that was left out for this is a [SessionDiagnostic.CandidateUnavailable].
     *
     * Android and Apple's systems say which addresses are the VPN's. Another system may not say so much, or not that its default network is no VPN (every JVM on a desktop):
     * there only the address is used that the system sends from by itself. A server with several addresses on a JVM, and an application that wants the others for
     * a second route, take [AroundVpn.Allowed].
     */
    public val aroundVpn: AroundVpn,
    /**
     * Which of this host's networks a connection may use: Wi-Fi and cable only, for example. One that is left out has no socket and is not told to the peer. Where
     * the system does not say what a network is, it is left out too.
     */
    public val networks: AllowedNetworks,
    /** Whether a second way to the peer is kept ready beside the one in use, and what that costs. */
    public val secondRoute: SecondRoute,
    /**
     * How long a close waits for the peer to hear of it and for what was sent to arrive (RFC 4960 §9.2), before the sockets go. It ends as soon
     * as that is done, and is skipped when there is nobody to tell.
     */
    public val gracefulShutdownTimeout: Duration,
) {
    public class Builder internal constructor() {
        /** @see OwnStackConfig.sockets */
        public var sockets: WebRtcSockets = WebRtcSockets.Own

        /** @see OwnStackConfig.hostNames */
        public var hostNames: HostNames = HostNames.Default

        /** @see OwnStackConfig.bufferFactory */
        public var bufferFactory: BufferFactory = networkBuffer()

        /** @see OwnStackConfig.iceRestart */
        public var iceRestart: IceRestartPolicy = IceRestartPolicy.Automatic

        /** @see OwnStackConfig.secondRoute */
        public var secondRoute: SecondRoute = SecondRoute.Ready

        /** @see OwnStackConfig.aroundVpn */
        public var aroundVpn: AroundVpn = WEBRTC_AROUND_VPN

        /** @see OwnStackConfig.networks */
        public var networks: AllowedNetworks = AllowedNetworks.All

        /** @see OwnStackConfig.gracefulShutdownTimeout */
        public var gracefulShutdownTimeout: Duration = 2.seconds

        private val ice = IceConfig.Builder()
        private val sctp = SctpConfig.Builder()

        public fun ice(configure: IceConfig.Builder.() -> Unit): Unit = ice.configure()

        /** [webRtc] answers [WebRtcUnavailable.BadSettings] when the options do not go together. */
        public fun sctp(configure: SctpConfig.Builder.() -> Unit): Unit = sctp.configure()

        internal fun build(): OwnStackConfig =
            OwnStackConfig(
                sockets,
                hostNames,
                bufferFactory,
                ice.build(bufferFactory),
                sctp.build(bufferFactory),
                iceRestart,
                aroundVpn,
                networks,
                secondRoute,
                gracefulShutdownTimeout,
            )
    }
}

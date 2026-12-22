package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.networkBuffer
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlin.time.Duration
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
    public val ownStack: OwnStackConfig,
) {
    public class Builder internal constructor() {
        /** @see WebRtcConfig.iceServers */
        public var iceServers: List<IceServer> = emptyList()

        /** @see WebRtcConfig.candidates */
        public var candidates: CandidateOffer = CandidateOffer.All

        private val ownStack = OwnStackConfig.Builder()

        /** Settings for the platforms on which this library is the stack. A page's connections are the browser's, and these are not used there. */
        public fun ownStack(configure: OwnStackConfig.Builder.() -> Unit): Unit = ownStack.configure()

        internal fun build(): WebRtcConfig = WebRtcConfig(iceServers, candidates, ownStack.build())
    }
}

/** What a browser decides by itself and this library's own stack asks the application: see [WebRtcConfig.Builder.ownStack]. */
public class OwnStackConfig private constructor(
    /** What the peer learns of this host's addresses. */
    public val hostNames: HostNames,
    /**
     * Memory for every layer. It must be memory the platform can send from, as [networkBuffer] is; a process that lives long passes a pool of
     * it. Whoever made it closes it, after the [WebRtc].
     */
    public val bufferFactory: BufferFactory,
    public val ice: IceConfig,
    public val sctp: SctpConfig,
    /** Whether a connection restarts ICE by itself when the network moves under it. A browser's asks for it with `negotiationNeeded`. */
    public val iceRestart: IceRestartPolicy,
    /**
     * How long a close waits for the peer to hear of it and for what was sent to arrive (RFC 4960 §9.2), before the sockets go. It ends as soon
     * as that is done, and is skipped when there is nobody to tell.
     */
    public val gracefulShutdownTimeout: Duration,
) {
    public class Builder internal constructor() {
        /** @see OwnStackConfig.hostNames */
        public var hostNames: HostNames = HostNames.Default

        /** @see OwnStackConfig.bufferFactory */
        public var bufferFactory: BufferFactory = networkBuffer()

        /** @see OwnStackConfig.iceRestart */
        public var iceRestart: IceRestartPolicy = IceRestartPolicy.Manual

        /** @see OwnStackConfig.gracefulShutdownTimeout */
        public var gracefulShutdownTimeout: Duration = 2.seconds

        private val ice = IceConfig.Builder()
        private val sctp = SctpConfig.Builder()

        public fun ice(configure: IceConfig.Builder.() -> Unit): Unit = ice.configure()

        /** @throws IllegalArgumentException from [webRtc] when the options do not go together. */
        public fun sctp(configure: SctpConfig.Builder.() -> Unit): Unit = sctp.configure()

        internal fun build(): OwnStackConfig =
            OwnStackConfig(
                hostNames,
                bufferFactory,
                ice.build(bufferFactory),
                sctp.build(bufferFactory),
                iceRestart,
                gracefulShutdownTimeout,
            )
    }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.IceServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext

/**
 * Makes peer connections and owns what they share. One is enough for a process, a page or a server, however many connections it has.
 *
 * ```
 * val webRtc =
 *     when (val support = webRtc(scope) { iceServers = listOf(IceServer("stun:stun.example.org")) }) {
 *         is WebRtcSupport.Available -> support.webRtc
 *         is WebRtcSupport.Unavailable -> return tell(support.why)
 *     }
 * val pc = webRtc.peerConnection()
 * ```
 *
 * Everything it makes lives in the scope it was given: when that is cancelled, every connection is closed in order, and its peer is told. A
 * connection that fails does not touch the scope or the other connections. The scope may be the main thread's; nothing of a connection's work
 * is done there.
 */
public class WebRtc internal constructor(
    scope: CoroutineScope,
    /** What [webRtc] was told. */
    public val config: WebRtcConfig,
    private val platform: PlatformWebRtc,
) {
    private val life = SupervisorJob(scope.coroutineContext[Job])
    private val scope = scope + life

    /**
     * A new connection. Its certificate, which every description needs, is made in the background from now on; it does nothing else until it is
     * asked for a description or a channel. One that is not used after all is closed like any other.
     *
     * @param iceServers in place of the configured ones, for TURN credentials that are made anew for each connection.
     * @throws WebRtcException when this has been closed, or the browser does not take the [iceServers].
     */
    public fun peerConnection(iceServers: List<IceServer> = config.iceServers): PeerConnection {
        if (!scope.isActive) throw WebRtcException(WebRtcErrorKind.Closed(Side.Here))
        return platform.peerConnection(scope, iceServers)
    }

    /**
     * Closes every connection, all at the same time and each as [PeerConnection.close] does, and returns when they have given everything
     * back. It does so also for a caller that has been cancelled. A second call does nothing.
     */
    public suspend fun close(): Unit = withContext(NonCancellable) { life.cancelAndJoin() }
}

/** Whether there is WebRTC where this runs. */
public sealed interface WebRtcSupport {
    public class Available internal constructor(
        public val webRtc: WebRtc,
    ) : WebRtcSupport

    /** There is none, and no setting changes that: [why] is about the platform and not about the moment. */
    public class Unavailable internal constructor(
        public val why: WebRtcUnavailable,
    ) : WebRtcSupport {
        override fun equals(other: Any?): Boolean = other is Unavailable && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Unavailable(why=$why)"
    }
}

/** Why a platform has no WebRTC. */
public sealed interface WebRtcUnavailable {
    /**
     * JavaScript outside a browser (Node). There is no `RTCPeerConnection`, and our own stack needs a key agreement that blocks, which its
     * WebCrypto does not have.
     */
    public data object NoBlockingKeyAgreement : WebRtcUnavailable

    /** WebAssembly outside a browser. There is no `RTCPeerConnection`, and there are no UDP sockets for our own stack. */
    public data object NoDatagramTransport : WebRtcUnavailable
}

/**
 * WebRTC on this platform: this library's own stack on the JVM, Android, Linux and Apple's systems, and the browser's in a page.
 *
 * @throws IllegalArgumentException when the settings of [OwnStackConfig.sctp] do not go together.
 */
public fun webRtc(
    scope: CoroutineScope,
    configure: WebRtcConfig.Builder.() -> Unit = {},
): WebRtcSupport {
    val config = WebRtcConfig.Builder().apply(configure).build()
    return when (val platform = platformWebRtc(config)) {
        is Platform.Has -> WebRtcSupport.Available(WebRtc(scope, config, platform.webRtc))
        is Platform.HasNot -> WebRtcSupport.Unavailable(platform.why)
    }
}

/** How this platform makes a connection. */
internal fun interface PlatformWebRtc {
    fun peerConnection(
        scope: CoroutineScope,
        iceServers: List<IceServer>,
    ): PeerConnection
}

internal sealed interface Platform {
    class Has(
        val webRtc: PlatformWebRtc,
    ) : Platform

    class HasNot(
        val why: WebRtcUnavailable,
    ) : Platform
}

internal expect fun platformWebRtc(config: WebRtcConfig): Platform

package com.ditchoom.webrtc

import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.handedOver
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
 * val pc = webRtc.peerConnection().getOrElse { return tell(it) }
 * ```
 *
 * Everything it makes lives in the scope it was given: when that is cancelled, every connection is closed in order, and its peer is told. A
 * connection that fails does not touch the scope or the other connections. One that its peer has ended has given back its sockets, keys and timers;
 * what stays here until it is closed is a few hundred bytes, or the messages that nobody has read and three kilobytes. The scope may be the main thread's; nothing of a connection's work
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

    init {
        life.invokeOnCompletion { platform.close() }
    }

    /**
     * A new connection. Its certificate, which every description needs, is made in the background from now on; it does nothing else until it is
     * asked for a description or a channel. One that is not used after all is closed like any other.
     *
     * @param iceServers in place of the configured ones, for TURN credentials that are made anew for each connection.
     * Fails with [WebRtcClosed] when this has been closed, and with [BrowserRefused] when the browser does not take the [iceServers].
     */
    public fun peerConnection(iceServers: List<IceServer> = config.iceServers): Outcome<PeerConnection, PeerNotCreated> {
        if (!scope.isActive) return Outcome.failed(WebRtcClosed(Side.Here))
        return try {
            Outcome.ok(platform.peerConnection(scope, iceServers))
        } catch (e: WebRtcException) {
            Outcome.failed(e.peerNotCreated())
        }
    }

    /**
     * Closes every connection, all at the same time and each as [PeerConnection.close] does, and returns when they have given everything
     * back, those that had ended before as well, and the threads they shared have too, for which it waits [Shutdown.DEFAULT_WITHIN] at most. A
     * thread is later than that only when it is stuck. It holds memory then, and this does not say so: whoever closes a pool that was given as the
     * buffer factory asks `close(how)`, which does. This ends the connections also for a caller that has been cancelled. A second call does nothing.
     */
    public suspend fun close() {
        close(Shutdown.Immediate)
    }

    // API REVIEW: socket's own types, so its `transport` is an api dependency now; and whether [how] is to bound the connections' own ends as well.

    /**
     * [close], and says what it left. After [ShutdownReport.Clean] a pool that was given as the buffer factory can be closed right away, and after
     * [ShutdownReport.Incomplete] it must not be. A later call says whether what was late has come back.
     *
     * The connections end the same way whatever [how] says, each within `OwnStackConfig.gracefulShutdownTimeout`; [how] is how long this waits after
     * that for the threads they shared. A [DataChannel.send] that waits in another coroutine meanwhile has its text encoded there, and gives that
     * back as it throws. In a browser the answer is always [ShutdownReport.Clean], as nothing of the application's is held there.
     */
    public suspend fun close(how: Shutdown): ShutdownReport =
        withContext(NonCancellable) {
            life.cancelAndJoin()
            platform.close(how)
        }
}

/** Whether there is WebRTC where this runs. */
public sealed interface WebRtcSupport {
    public class Available internal constructor(
        public val webRtc: WebRtc,
    ) : WebRtcSupport

    /** There is none, and asking again does not change that. */
    public class Unavailable internal constructor(
        public val why: WebRtcUnavailable,
    ) : WebRtcSupport {
        override fun equals(other: Any?): Boolean = other is Unavailable && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Unavailable(why=$why)"
    }
}

/** Why there is no WebRTC. */
public sealed interface WebRtcUnavailable {
    /**
     * JavaScript (Node) and WebAssembly outside a browser. There is no `RTCPeerConnection`, and our own stack, which runs there, has no UDP sockets
     * it can use.
     */
    public data object NoDatagramTransport : WebRtcUnavailable

    /** Another [WebRtc] is or was on the port of [WebRtcSockets.On]. One serves all connections of a port. */
    public data object PortTaken : WebRtcUnavailable

    /**
     * The settings contradict each other, as a receive limit that the receive window cannot hold ([OwnStackConfig.sctp]). [why] says which, in words
     * for a person. It is the caller's own mistake, found when [webRtc] is asked, and nothing is thrown for it.
     */
    public class BadSettings internal constructor(
        public val why: String,
    ) : WebRtcUnavailable {
        override fun equals(other: Any?): Boolean = other is BadSettings && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "BadSettings(why=$why)"
    }
}

/**
 * WebRTC on this platform: this library's own stack on the JVM, Android, Linux and Apple's systems, and the browser's in a page.
 *
 * Answers [WebRtcSupport.Unavailable] with [WebRtcUnavailable.BadSettings] when the settings of [OwnStackConfig.sctp] do not go together.
 */
public fun webRtc(
    scope: CoroutineScope,
    configure: WebRtcConfig.Builder.() -> Unit = {},
): WebRtcSupport {
    val builder = WebRtcConfig.Builder().apply(configure)
    val config =
        try {
            builder.build()
        } catch (e: IllegalArgumentException) {
            return WebRtcSupport.Unavailable(WebRtcUnavailable.BadSettings(e.message ?: "the settings do not go together"))
        }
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

    /** Every connection has ended, and there will be no other. */
    fun close() = Unit

    /** [close], and returns once what they shared is given back, or at the limit of [how]. */
    suspend fun close(how: Shutdown): ShutdownReport {
        close()
        // Nobody looked whether the last bytes arrived: an implementation that did says so itself.
        return handedOver()
    }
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

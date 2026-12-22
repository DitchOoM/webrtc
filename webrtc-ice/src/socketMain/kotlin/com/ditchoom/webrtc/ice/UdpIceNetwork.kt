@file:OptIn(InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.Fragmentation
import com.ditchoom.udp.GroupLoop
import com.ditchoom.udp.GroupPort
import com.ditchoom.udp.GroupStack
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkBind
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.LinkSpecBuilder
import com.ditchoom.udp.Opened
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The operating system's UDP sockets as an [IceNetwork], on the system's monotonic clock. One network serves any number of sessions.
 *
 * A session's loop runs on the platform's I/O pool and never on the application's dispatcher: its sockets, its cryptography and its
 * waiting are all there, so the scope may be the main thread's. Each open session holds one thread of that pool.
 *
 * Datagrams may be cut on their way: the sockets do not set the don't-fragment bit.
 *
 * @param bufferFactory memory for the sockets' own scratch; it must be memory the platform can send from, as [networkBuffer] is.
 */
@InternalIceApi
public class UdpIceNetwork internal constructor(
    engine: Lazy<DatagramEngine>,
    private val poller: () -> PollerOpened,
    private val blocking: CoroutineDispatcher,
    time: TimeSource,
    private val enumerator: InterfaceEnumerator = systemInterfaceEnumerator(),
) : IceNetwork {
    public constructor(bufferFactory: BufferFactory = networkBuffer()) :
        this(lazy { udpEngine(bufferFactory) }, ::openLinkPoller, blockingThreads, TimeSource.Monotonic)

    private val origin = time.markNow()

    /** Loaded when the first loop needs it, and on its thread. */
    private val engine by engine

    override val setup: CoroutineContext get() = blocking

    override fun enter(): LoopNetwork =
        when (val opened = poller()) {
            is PollerOpened.Opened -> UdpLoop(engine, opened.poller, blocking, origin, enumerator)
            is PollerOpened.Refused -> NoSockets(opened.why, origin)
        }

    override fun networkChanged(): Unit = engine.networkChanged()
}

private fun TimeMark.asNanos(): Nanos = Nanos(elapsedNow().inWholeNanoseconds)

/** How long a wait that begins at [now] may take. */
private fun DatagramWake.from(now: Nanos): Duration = fold({ Duration.INFINITE }, { (it.raw - now.raw).nanoseconds })

private class UdpLoop(
    private val engine: DatagramEngine,
    private val poller: LinkPoller,
    private val blocking: CoroutineDispatcher,
    private val origin: TimeMark,
    private val enumerator: InterfaceEnumerator,
) : LoopNetwork {
    private val gate = WakeGate(poller)

    override val context: CoroutineContext get() = blocking

    override fun now(): Nanos = origin.asNanos()

    override fun open(
        at: TransportAddress,
        fragmentation: EndFragmentation,
    ): EndOpened {
        val cut =
            when (fragmentation) {
                EndFragmentation.Allowed -> Fragmentation.Allowed
                EndFragmentation.Forbidden -> Fragmentation.DontFragment
            }
        return when (val opened = hosted(LinkSpecBuilder(LinkBind.At(at.toPeerKey())).fragmentation(cut).build())) {
            is Opened.Refused -> EndOpened.Refused(opened.refusal)
            is Opened.Link -> EndOpened.Opened(opened.local.toTransportAddress(), WatchedLink(opened.link))
        }
    }

    override fun openGroup(
        group: IpAddress,
        port: UShort,
    ): GroupOpened {
        val stack = if (group is IpAddress.V4) GroupStack.V4 else GroupStack.V6
        val bind = LinkBind.Group(stack, port.toInt(), GroupPort.Shared, GroupLoop.HearOwn)
        return when (val opened = hosted(LinkSpecBuilder(bind).hopLimit(HopLimit.of(FARTHEST)).build())) {
            is Opened.Refused -> GroupOpened.Refused(opened.refusal)
            is Opened.Link -> {
                val link = WatchedLink(opened.link)
                val reach = JoinedInterfaces(group, opened.groups, enumerator)
                if (reach.interfaces().isNotEmpty()) {
                    GroupOpened.Opened(opened.local.toTransportAddress(), link, reach)
                } else {
                    link.close()
                    GroupOpened.Refused(reach.refusal)
                }
            }
        }
    }

    /** Opens what [spec] says and waits on it, or says why not. */
    private fun hosted(spec: LinkSpec): Opened {
        val opened =
            try {
                engine.open(spec)
            } catch (
                // An engine answers with a refusal. What it throws instead is still about this address and not about the session.
                @Suppress("SwallowedException") e: UnsupportedOperationException,
            ) {
                return Opened.Refused(DatagramRefusal.Address.FamilyUnsupported)
            } catch (
                @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
            ) {
                return Opened.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
            }
        if (opened !is Opened.Link || (opened.local.family != PeerFamily.Unknown && watch(opened.link) == Watched.Yes)) return opened
        opened.link.close()
        return Opened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
    }

    private fun watch(link: DatagramLink): Watched =
        when (val waits = link.waits) {
            is LinkWaits.Channel, is LinkWaits.Readiness -> poller.watch(link)
            is LinkWaits.Callbacks -> {
                waits.wake.install(::wake)
                Watched.Yes
            }
            LinkWaits.Completions -> Watched.NotThisWay
        }

    override suspend fun park(until: DatagramWake) {
        val wait = until.from(now())
        if (!wait.isPositive() || !gate.arm()) return yield()
        try {
            coroutineScope {
                // Ends before this function does, whatever happens: the poller is one thread's at a time.
                val blocked = launch(blocking) { poller.block(wait) }
                try {
                    blocked.join()
                } catch (e: CancellationException) {
                    wake()
                    throw e
                }
            }
        } finally {
            gate.disarm()
        }
    }

    override fun wake() = gate.wake()

    override fun close() {
        poller.close()
        gate.close()
    }

    private inner class WatchedLink(
        private val inner: DatagramLink,
    ) : DatagramLink by inner {
        override fun close(): LinkClosed {
            poller.unwatch(inner)
            return inner.close()
        }
    }

    private companion object {
        /** RFC 6762 section 11: a neighbour may ignore what does not have it. */
        const val FARTHEST = 255
    }
}

/** A loop the system gave nothing to wait on sockets with: it opens none and says [why], so its session ends with a reason. */
private class NoSockets(
    private val why: DatagramRefusal,
    private val origin: TimeMark,
) : LoopNetwork {
    private val news = Channel<Unit>(Channel.CONFLATED)

    override fun now(): Nanos = origin.asNanos()

    override fun open(
        at: TransportAddress,
        fragmentation: EndFragmentation,
    ): EndOpened = EndOpened.Refused(why)

    override fun openGroup(
        group: IpAddress,
        port: UShort,
    ): GroupOpened = GroupOpened.Refused(why)

    override suspend fun park(until: DatagramWake) {
        val wait = until.from(now())
        if (wait.isPositive()) withTimeoutOrNull(wait) { news.receive() } else yield()
    }

    override fun wake() {
        news.trySend(Unit)
    }

    override fun close(): Unit = Unit
}

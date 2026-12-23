@file:OptIn(InternalDatagramLoopApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.MonotonicClock
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.Shutdown
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.DatagramEngines
import com.ditchoom.udp.DatagramLoops
import com.ditchoom.udp.EngineFound
import com.ditchoom.udp.GroupPort
import com.ditchoom.udp.GroupStack
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkBind
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.LoopEnd
import com.ditchoom.udp.LoopsOptions
import com.ditchoom.udp.Opened
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import com.ditchoom.udp.DatagramLoop as SharedLoop
import com.ditchoom.udp.LoopCommand as SharedLoopCommand

/**
 * The operating system's UDP sockets as an [IceNetwork], on the system's monotonic clock. One network serves any number of sessions.
 *
 * Its sessions run on two threads at most, which they share, and never on the application's dispatcher: their sockets, their cryptography and
 * their waiting are all there, so an application's scope may be the main thread's. A thread is started when the first session needs it, and
 * [close] ends them.
 *
 * @param bufferFactory memory for the sockets' own scratch; it must be memory the platform can send from, as [networkBuffer] is.
 */
@InternalIceApi
public class UdpIceNetwork internal constructor(
    /** Loaded when the first session needs them. */
    private val loops: Lazy<DatagramLoops>,
    private val clock: Clock = MonotonicClock,
    private val enumerator: InterfaceEnumerator = systemInterfaceEnumerator(),
) : IceNetwork {
    public constructor(bufferFactory: BufferFactory = networkBuffer()) : this(lazy { loopsOfThisHost(bufferFactory) })

    override val setup: CoroutineContext get() = blockingThreads

    override fun enter(): LoopNetwork = UdpEnds(loops.value, clock, enumerator)

    override fun networkChanged() {
        if (loops.isInitialized()) loops.value.engine.networkChanged()
    }

    override fun close() {
        if (loops.isInitialized()) loops.value.close()
    }

    /** Not longer than a graceful shutdown takes by default: a thread that has not ended by then is stuck in somebody's code. */
    override suspend fun closeAndWait() {
        if (loops.isInitialized()) loops.value.close(Shutdown.Immediate)
    }
}

/**
 * A handshake takes milliseconds of one, and every session on it waits meanwhile, so one is too few. With 200 pairs opened at once on 8 cores of
 * Linux, two were as fast as four (2.5 to 2.7 s) and faster than one (2.9 to 3.5) or eight (2.8 to 3.0).
 */
private const val THREADS = 2

internal fun loopsOfThisHost(factory: BufferFactory): DatagramLoops =
    when (val found = DatagramEngines.ofThisHost(factory)) {
        is EngineFound.Ready -> found.loops(MonotonicClock, LoopsOptions.Default.withThreads(THREADS).withName("webrtc"))
        // Every target this is compiled for has an engine.
        is EngineFound.Unavailable -> throw UnsupportedOperationException("no datagram engine: ${found.why}")
    }

private class UdpEnds(
    private val loops: DatagramLoops,
    private val clock: Clock,
    private val enumerator: InterfaceEnumerator,
) : HostingLoop {
    private val engine: DatagramEngine get() = loops.engine

    override fun now(): Nanos = clock.now()

    /** On the machine's thread, so where the system takes long to bind a socket, the other sessions of that thread wait as well. */
    override fun open(
        at: TransportAddress,
        fragmentation: EndFragmentation,
    ): EndOpened {
        val cut =
            when (fragmentation) {
                EndFragmentation.Allowed -> Fragmentation.Allowed
                EndFragmentation.Forbidden -> Fragmentation.Forbidden
            }
        return when (val opened = bound(LinkSpec.of(LinkBind.At(at.toPeerKey())).withFragmentation(cut))) {
            is Opened.Refused -> EndOpened.Refused(opened.refusal)
            is Opened.Link -> EndOpened.Opened(opened.local.toTransportAddress(), opened.link)
        }
    }

    override fun openGroup(
        group: IpAddress,
        port: UShort,
    ): GroupOpened {
        val stack = if (group is IpAddress.V4) GroupStack.V4 else GroupStack.V6
        val bind =
            LinkBind.Group
                .of(stack)
                .withPort(port.toInt())
                .withSharing(GroupPort.Shared)
        return when (val opened = bound(LinkSpec.of(bind).withHopLimit(HopLimit.of(FARTHEST)))) {
            is Opened.Refused -> GroupOpened.Refused(opened.refusal)
            is Opened.Link -> {
                val reach = JoinedInterfaces(group, opened.groups, enumerator)
                if (reach.interfaces().isNotEmpty()) {
                    GroupOpened.Opened(opened.local.toTransportAddress(), opened.link, reach)
                } else {
                    opened.link.close()
                    GroupOpened.Refused(reach.refusal)
                }
            }
        }
    }

    private fun bound(spec: LinkSpec): Opened =
        try {
            engine.open(spec)
        } catch (
            // An engine answers with a refusal. What it throws instead is still about this address and not about the session.
            @Suppress("SwallowedException") e: UnsupportedOperationException,
        ) {
            Opened.Refused(DatagramRefusal.Address.FamilyUnsupported)
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
        ) {
            Opened.Refused(DatagramRefusal.LinkRefusal.Broken.Invalid)
        }

    override fun host(
        machine: DatagramMachine,
        ended: (HostedEnd) -> Unit,
    ): HostedMachine =
        Hosted(
            loops.host(machine) { how ->
                ended(
                    when (how) {
                        LoopEnd.Closed -> HostedEnd.Closed
                        is LoopEnd.MachineThrew -> HostedEnd.Threw(how.cause.cause)
                        is LoopEnd.LoopFailed -> HostedEnd.Threw(how.cause.cause)
                    },
                )
            },
        )

    override fun close(): Unit = Unit

    private companion object {
        /** RFC 6762 section 11: a neighbour may ignore what does not have it. */
        const val FARTHEST = 255
    }
}

private class Hosted(
    private val on: SharedLoop,
) : HostedMachine {
    override fun post(command: LoopCommand) =
        on.post(
            object : SharedLoopCommand {
                /** What it throws ends the machine. Whoever waits for the command hears of that from here: the loop has it no more. */
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) {
                    try {
                        command.run(host, now)
                    } catch (
                        @Suppress("TooGenericExceptionCaught") threw: Throwable,
                    ) {
                        command.ended()
                        throw threw
                    }
                }

                override fun gone(how: LoopEnd) = command.ended()
            },
        )

    /** One command for every [wake], and whether it is on its way. */
    private val nudge =
        object : SharedLoopCommand {
            val posted = AtomicBoolean(false)

            /** The machine is flushed after it. What is new from here on needs another one. */
            override fun run(
                host: DatagramHost,
                now: Nanos,
            ) = posted.store(false)
        }

    override fun wake() {
        if (nudge.posted.compareAndSet(expectedValue = false, newValue = true)) on.post(nudge)
    }

    override fun close() = on.close()
}

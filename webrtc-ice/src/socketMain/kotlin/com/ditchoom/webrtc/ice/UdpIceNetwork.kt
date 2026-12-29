@file:OptIn(InternalDatagramLoopApi::class, InternalSocketApi::class, ExperimentalAtomicApi::class)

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
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.network.AddressUse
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
import kotlin.concurrent.atomics.AtomicInt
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
    /** Asked from the first session on: what they know then is there before it gathers. It closes them. */
    public val addresses: Lazy<HostAddresses> = lazy { HostAddresses.ofTheSystem() },
    ports: IcePorts = IcePorts.OfTheSystem,
) : IceNetwork {
    /**
     * @param ports what an end gets that asks for no port of its own.
     * @param addresses which of this host's addresses an end may stand on. They are this network's to close.
     */
    public constructor(
        bufferFactory: BufferFactory = networkBuffer(),
        ports: IcePorts = IcePorts.OfTheSystem,
        addresses: Lazy<HostAddresses> = lazy { HostAddresses.ofTheSystem() },
    ) : this(lazy { loopsOfThisHost(bufferFactory) }, addresses = addresses, ports = ports)

    private val ports = PortSupply.of(ports)

    override val setup: CoroutineContext get() = blockingThreads

    override fun enter(): LoopNetwork = UdpEnds(loops.value, clock, addresses.value.among(enumerator), addresses.value, ports)

    override fun networkChanged() {
        if (loops.isInitialized()) loops.value.engine.networkChanged()
    }

    override fun close() {
        if (loops.isInitialized()) loops.value.close()
        if (addresses.isInitialized()) addresses.value.close()
    }

    override suspend fun close(how: Shutdown): ShutdownReport {
        close()
        return if (loops.isInitialized()) loops.value.close(how) else ShutdownReport.Clean
    }
}

/**
 * A handshake takes milliseconds of one, and every session on it waits meanwhile, so one is too few. With 200 pairs opened at once on 8 cores of
 * Linux, two were as fast as four (2.5 to 2.7 s) and faster than one (2.9 to 3.5) or eight (2.8 to 3.0).
 */
private const val THREADS = 2

/** Where the port of an end comes from that asks for none. */
private sealed interface PortSupply {
    data object OfTheSystem : PortSupply

    /** The ports of [range] in turn, so that one just given back rests while the others are used. */
    class OutOf(
        val range: IcePorts.Range,
    ) : PortSupply {
        val size: Int = range.last - range.first + 1
        private val drawn = AtomicInt(0)

        fun next(): UShort = (range.first + drawn.fetchAndAdd(1).mod(size)).toUShort()
    }

    companion object {
        fun of(ports: IcePorts): PortSupply =
            when (ports) {
                IcePorts.OfTheSystem -> OfTheSystem
                is IcePorts.Range -> OutOf(ports)
            }
    }
}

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
    private val addresses: HostAddresses,
    private val ports: PortSupply,
) : HostingLoop {
    private val engine: DatagramEngine get() = loops.engine

    override fun now(): Nanos = clock.now()

    override fun networkOf(
        address: IpAddress,
        interfaces: List<LocalInterface>,
    ): AddressNetwork = addresses.networkOf(address, interfaces)

    override val heard: Any get() = addresses.heard

    override fun open(
        at: TransportAddress,
        fragmentation: EndFragmentation,
    ): EndOpened =
        when (ports) {
            PortSupply.OfTheSystem -> openAt(at, fragmentation)
            is PortSupply.OutOf -> if (at.port.toInt() == 0) openIn(ports, at.ip, fragmentation) else openAt(at, fragmentation)
        }

    /** At the first port of [supply] that no other socket holds. */
    private fun openIn(
        supply: PortSupply.OutOf,
        ip: IpAddress,
        fragmentation: EndFragmentation,
    ): EndOpened {
        repeat(supply.size) {
            val opened = openAt(TransportAddress(ip, supply.next()), fragmentation)
            if (opened !is EndOpened.Refused || opened.why != DatagramRefusal.Address.InUse) return opened
        }
        return EndOpened.NoPortFree(supply.range)
    }

    /** On the machine's thread, so where the system takes long to bind a socket, the other sessions of that thread wait as well. */
    private fun openAt(
        at: TransportAddress,
        fragmentation: EndFragmentation,
    ): EndOpened {
        val cut =
            when (fragmentation) {
                EndFragmentation.Allowed -> Fragmentation.Allowed
                EndFragmentation.Forbidden -> Fragmentation.Forbidden
            }

        fun spec(binding: NetworkBinding) = LinkSpec.of(LinkBind.At(at.toPeerKey()), binding).withFragmentation(cut)
        val binding =
            when (val use = addresses.toOpen(at.ip)) {
                is AddressUse.With -> use.binding
                is AddressUse.Not -> return EndOpened.NotAllowed(use.refusal())
            }
        val atHome = bound(spec(binding))
        val leftToRoutes = atHome is Opened.Refused && atHome.refusal.leavesItToRoutes
        return when (val opened = if (leftToRoutes) bound(spec(NetworkBinding.DefaultRoute)) else atHome) {
            is Opened.Refused -> EndOpened.Refused(opened.refusal)
            is Opened.Link ->
                EndOpened.Opened(
                    opened.local.toTransportAddress(),
                    opened.link,
                    Home(at.ip, binding),
                )
        }
    }

    /** What [address] was bound to, compared with what it would be now. That nobody says whose it is any more is no news of another network. */
    private inner class Home(
        private val address: IpAddress,
        private val binding: NetworkBinding,
    ) : EndHome {
        override fun hasLostTheAddress(): Boolean {
            val now = addresses.at(address)
            return now is AddressUse.With && now.binding != NetworkBinding.DefaultRoute && now.binding != binding
        }

        override fun mayStand(): Boolean = addresses.at(address) is AddressUse.With
    }

    /** An engine that binds to no network, or a system that does not let an application choose one (under a VPN), sends as it sees fit. */
    private val DatagramRefusal.OpenRefusal.leavesItToRoutes: Boolean
        get() = this is DatagramRefusal.Pin && this != DatagramRefusal.Pin.NetworkGone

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
        return when (val opened = bound(LinkSpec.of(bind, NetworkBinding.DefaultRoute).withHopLimit(HopLimit.of(FARTHEST)))) {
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

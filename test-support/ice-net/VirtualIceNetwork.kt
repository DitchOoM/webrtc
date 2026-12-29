@file:OptIn(InternalLinkLoopApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkGroupReach
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.Via
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.Driven
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndHome
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.GroupOpened
import com.ditchoom.webrtc.ice.GroupReach
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.ice.driveDatagrams
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.yield
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.nanoseconds

/**
 * An [IceNetwork] over one [VirtualDatagramNet], on the clock of a coroutine test: [clockNanos] reads the test scheduler, and a loop
 * waits by suspending on it, so a session's whole life runs in virtual time.
 */
internal class VirtualIceNetwork(
    private val factory: BufferFactory,
    latencyNanos: Long = 0,
    /** Where the network turns the machines, if it does ([VirtualLoops]). */
    private val outside: CoroutineScope? = null,
    /** How many datagrams wait at one end: about as many small ones as the memory of a socket holds by default. */
    slots: Int = 256,
    private val wakes: Wakes = Wakes.Everybody,
    private val clockNanos: () -> Long,
) : IceNetwork {
    /** Who looks when a loop has sent something. */
    enum class Wakes {
        /** Every loop, so that also what was sent past them, on a link of [net] itself, is noticed. */
        Everybody,

        /** The loops with an end it goes to: what makes thousands of them on one network affordable. */
        Addressed,
    }

    val net = VirtualDatagramNet(factory, latencyNanos, slots)
    private val loops = ArrayList<Loop>()
    private val open = HashMap<TransportAddress, DatagramLink>()
    private val owners = HashMap<PeerKey, Loop>()

    /** The loops with an end something is on its way to since the last [Loop.announce]. */
    private val awaited = LinkedHashSet<Loop>()
    private var nextPort = 40_000
    private var announced = 0

    /** Decides which addresses cannot be opened. */
    var refuses: (TransportAddress) -> Boolean = { false }

    /** Decides from which addresses the system knows no way, though it still has them. */
    var strands: (TransportAddress) -> Boolean = { false }

    /** Decides which open ends may be sent from: a VPN that comes up leaves one beside it where it is. */
    var mayStand: (TransportAddress) -> Boolean = { true }
        set(value) {
            field = value
            heardNow = Any()
        }
    private var heardNow = Any()

    /** The ends open now. */
    val openEnds: Set<TransportAddress> get() = open.keys.toSet()

    private val servers = HashSet<TransportAddress>()

    /** The [openEnds] without those of servers ([serve]), which stay as long as the network. */
    val sessionEnds: Set<TransportAddress> get() = open.keys - servers

    /** Every end ever opened, in order. */
    val everOpened = ArrayList<TransportAddress>()

    /** Hosts [machine] on [ends], as a server beside the sessions. */
    fun serve(
        scope: CoroutineScope,
        machine: DatagramMachine,
        factory: BufferFactory,
        vararg ends: TransportAddress,
    ): DatagramLoop {
        val loop = enter()
        val driven = driveDatagrams(scope, loop, factory) { Driven(machine) }
        for (end in ends) {
            val opened = loop.open(end, EndFragmentation.Allowed) as EndOpened.Opened
            servers += opened.local
            driven.post(LoopCommand { host, _ -> host.add(end.toPeerKey(), opened.link) })
        }
        return driven
    }

    /** The interface under [end] goes away: its socket reports it is closed. */
    fun takeDown(end: TransportAddress) {
        open.getValue(end).close()
        for (loop in loops) loop.wake()
    }

    /** Nothing reaches [end] any more and nothing leaves it, and its socket knows nothing of that. */
    fun silence(end: TransportAddress) {
        val key = end.toPeerKey()
        net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from == key || to == key }
    }

    /** A network that turns the machines has a thread of its own for the rest as well. */
    override val setup: CoroutineContext
        get() = if (turnsThem()) checkNotNull(outside).coroutineContext.minusKey(Job) else EmptyCoroutineContext

    private fun turnsThem() = outside != null && VirtualLoops.turnedBy == VirtualLoops.TurnedBy.Network

    override fun enter(): LoopNetwork = enter(emptyList())

    private fun enter(ips: List<IpAddress>): LoopNetwork {
        val loop = Loop(ips).also { loops += it }
        return if (turnsThem()) HostedLoop(loop, checkNotNull(outside), factory) else loop
    }

    /** This network as a host with the addresses [ips] sees it, one of a family: only such a host can join a group. */
    fun hostAt(vararg ips: IpAddress): IceNetwork =
        object : IceNetwork {
            override val setup: CoroutineContext get() = this@VirtualIceNetwork.setup

            override fun enter(): LoopNetwork = enter(ips.toList())
        }

    /** Decides which hosts send to a group and reach nobody, themselves included, and are not told. */
    var swallowsGroups: (IpAddress) -> Boolean = { false }

    /** What a host's group links say the platform wants of the application. */
    var groupsNeed: LinkGroupReach = LinkGroupReach.Ready

    /** Decides which hosts cannot join a group. */
    var refusesGroups: (IpAddress) -> Boolean = { false }

    private inner class Loop(
        private val ips: List<IpAddress>,
    ) : ParkedLoop {
        private val news = Channel<Unit>(Channel.CONFLATED)

        override val heard: Any get() = heardNow

        private inner class Home(
            private val local: TransportAddress,
        ) : EndHome {
            override fun hasLostTheAddress(): Boolean = false

            override fun mayStand(): Boolean = this@VirtualIceNetwork.mayStand(local)
        }

        override fun now(): Nanos {
            val now = Nanos(clockNanos())
            if (now.raw > net.now.raw) net.advanceTo(now)
            return now
        }

        /** Nothing cuts a datagram on this net; a [NarrowRoute] in front of it does. */
        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened {
            now()
            if (refuses(at)) return EndOpened.Refused(DatagramRefusal.Address.Unavailable)
            val local = if (at.port.toInt() == 0) TransportAddress(at.ip, (nextPort++).toUShort()) else at
            if (local in open) return EndOpened.Refused(DatagramRefusal.Address.InUse)
            val inner = net.link(local.toPeerKey())
            val link = OpenLink(local, inner)
            open[local] = link
            owners[local.toPeerKey()] = this
            everOpened += local
            return EndOpened.Opened(local, link, Home(local))
        }

        override fun openGroup(
            group: IpAddress,
            port: UShort,
        ): GroupOpened {
            val ip = ips.firstOrNull { it.family == group.family }
            if (ip == null || refusesGroups(ip)) {
                return GroupOpened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
            }
            val opened =
                when (val end = open(TransportAddress(ip, port), EndFragmentation.Allowed)) {
                    is EndOpened.Refused -> return GroupOpened.Refused(end.why)
                    is EndOpened.NoPortFree -> return GroupOpened.Refused(DatagramRefusal.Address.InUse)
                    is EndOpened.NotAllowed -> return GroupOpened.Refused(DatagramRefusal.LinkRefusal.Broken.Unsupported)
                    is EndOpened.Opened -> end
                }
            val at = TransportAddress(group, port).toPeerKey()
            val members = groups.getOrPut(at) { LinkedHashSet() }
            members += opened.local.toPeerKey()
            return GroupOpened.Opened(opened.local, GroupLink(at, opened.local.toPeerKey(), opened.link), OneInterface(ip))
        }

        override suspend fun park(until: DatagramWake) {
            announce()
            val wait = until.earlier(net.nextDelivery()).fold({ Long.MAX_VALUE }, { it.raw - now().raw })
            when {
                wait <= 0 -> yield()
                wait == Long.MAX_VALUE -> news.receive()
                else -> waitFor(wait)
            }
        }

        /** What this loop sent is news for the others, who are woken to look when it arrives. */
        private fun announce() {
            if (net.takenCount == announced) return
            announced = net.takenCount
            for (loop in if (wakes == Wakes.Everybody) loops else awaited) if (loop !== this) loop.wake()
            awaited.clear()
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun waitFor(nanos: Long) =
            select {
                news.onReceive {}
                onTimeout(nanos.nanoseconds) {}
            }

        override fun wake() {
            news.trySend(Unit)
        }

        /** What it said last arrives as well. */
        override fun close() {
            announce()
            loops -= this
        }
    }

    private val noWay = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)
    private val groups = HashMap<PeerKey, MutableSet<PeerKey>>()

    /** Sends a datagram for [group] to every other member, as a network segment does; everything else as it is. */
    private class OneInterface(
        private val ip: IpAddress,
    ) : GroupReach {
        override fun interfaces(): List<Via> = listOf(Via.Unknown)

        override fun isThisHost(address: IpAddress): Boolean = address == ip

        override fun interfaceOf(address: IpAddress): Via = Via.Unknown
    }

    private inner class GroupLink(
        private val group: PeerKey,
        private val local: PeerKey,
        private val inner: DatagramLink,
    ) : DatagramLink by inner {
        private val ip = local.toTransportAddress().ip
        override val info: LinkInfo = LinkInfo.Nothing.with(LinkFacts.Groups, groupsNeed)
        private val copies = DatagramOutbox(inner, factory, 64, 1500)

        override fun send(records: SendRecords): SendResult {
            for (i in 0 until records.count) {
                val to = records.target(i)
                val memory = records.memory
                memory.setLimit(memory.capacity)
                memory.position(records.offset(i))
                memory.setLimit(records.offset(i) + records.length(i))
                val targets = if (to == group) groups.getValue(group).filterNot { swallowsGroups(ip) } else listOf(to)
                for (target in targets) {
                    memory.position(records.offset(i))
                    copies.put(target, local, memory)
                }
                memory.setLimit(memory.capacity)
                records.settle(i, RecordOutcome.Sent)
            }
            if (copies.count > 0) copies.consume((inner.send(copies) as SendResult.Took).count)
            return SendResult.Took(records.count)
        }

        override fun close(): LinkClosed {
            groups.getValue(group) -= local
            return inner.close()
        }
    }

    private inner class OpenLink(
        private val local: TransportAddress,
        private val inner: DatagramLink,
    ) : DatagramLink by inner {
        override fun send(records: SendRecords): SendResult {
            if (!strands(local)) {
                if (wakes == Wakes.Addressed) {
                    for (i in 0 until records.count) {
                        // Behind another address than its own an end can still be reached (VirtualDatagramNet.rebind): any may be the one.
                        owners[records.target(i)]?.let { awaited += it } ?: awaited.addAll(loops)
                    }
                }
                return inner.send(records)
            }
            for (i in 0 until records.count) records.settle(i, noWay)
            return SendResult.Took(records.count)
        }

        override fun close(): LinkClosed {
            open.remove(local)
            owners.remove(local.toPeerKey())
            return inner.close()
        }
    }
}

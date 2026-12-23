@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramLink
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.AfterTest

/** The two-agent worlds the ICE machine tests share: hosts of links on one virtual net, both sides knowing everything from the start. */
open class IceWorlds {
    open val factory: BufferFactory = BufferFactory.Default

    private val opened = ArrayList<Pair<DatagramHost, VirtualDatagramNet>>()

    /** The memory of a host is given back by its close only: WebAssembly's linear memory is not collected. */
    @AfterTest
    fun closeHosts() {
        for ((host, net) in opened) host.close(net.now)
        opened.clear()
    }

    fun v4(
        c: Int,
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((10 shl 24) or (0 shl 16) or (c shl 8) or d).toUInt()), port.toUShort())

    /** The names the layer above ICE sees: fixed, whatever pair is selected. */
    val upperA = PeerKey.v4(9, 0xC0000201L)
    val upperB = PeerKey.v4(9, 0xC0000202L)

    class Peer internal constructor(
        val machine: IceMachine,
        val host: DatagramHost,
        internal val upper: PayloadPeer,
        val addresses: List<TransportAddress>,
        val agent: IceAgent,
        /** How often it was told that nothing comes over the pair in use any more. */
        val stranded: () -> Int = { 0 },
        /** Its sockets, one for each address. */
        val links: List<VirtualDatagramLink> = emptyList(),
    ) {
        val connected get() = machine.state.let { it is IceConnectionState.Connected || it is IceConnectionState.Completed }
        val selected get() = (machine.path as? IcePath.Nominated)?.pair
    }

    inner class World(
        val net: VirtualDatagramNet,
        val alice: Peer,
        val bob: Peer,
    ) {
        val hosts get() = listOf(alice.host, bob.host)

        fun run(
            limit: Long = 120_000,
            done: () -> Boolean,
        ): Boolean = net.run(hosts, limit = Nanos(limit * MS), done = done)

        /** Runs [millis] of virtual time from now whatever happens. */
        fun runFor(millis: Long) {
            val until = net.now.raw + millis * MS
            net.run(hosts, limit = Nanos(until)) { net.now.raw >= until }
        }

        fun bothConnected() = alice.connected && bob.connected
    }

    fun peer(
        net: VirtualDatagramNet,
        role: IceRole,
        seed: Int,
        addresses: List<TransportAddress>,
        local: PeerKey,
        remote: PeerKey,
        config: IceConfig = IceConfig(bufferFactory = factory),
    ): Peer {
        val upper = PayloadPeer(local, remote)
        val agent = IceAgent(role, Random(seed), config)
        var stranded = 0
        val machine = IceMachine(agent, upper, local, remote, onStranded = { stranded++ })
        val host = DatagramHost(machine, factory).also { opened += it to net }
        val links = addresses.map { net.link(it.toPeerKey()) }
        for (link in links) host.add(link.local, link)
        for (a in addresses) machine.addLocalCandidate(IceCandidate.host(a))
        return Peer(machine, host, upper, addresses, agent, { stranded }, links)
    }

    /** Full ICE: both sides know every candidate and the other's credentials from the start. */
    fun world(
        aliceAddresses: List<TransportAddress>,
        bobAddresses: List<TransportAddress>,
        latencyMillis: Long = 0,
        config: IceConfig = IceConfig(bufferFactory = factory),
    ): World {
        val net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)
        val alice = peer(net, IceRole.Controlling, 1, aliceAddresses, upperA, upperB, config)
        val bob = peer(net, IceRole.Controlled, 2, bobAddresses, upperB, upperA, config)
        alice.machine.setRemoteCredentials(bob.machine.localCredentials)
        bob.machine.setRemoteCredentials(alice.machine.localCredentials)
        for (a in bobAddresses) alice.machine.addRemoteCandidate(IceCandidate.host(a))
        for (a in aliceAddresses) bob.machine.addRemoteCandidate(IceCandidate.host(a))
        return World(net, alice, bob)
    }

    class Apart(
        val forConsent: List<Long>,
        val others: List<Long>,
    )

    /**
     * What a side sent while it heard nothing, in milliseconds from the start: its checks for consent, which have a clock of 4 to 6 seconds whose first
     * turn is within 6 seconds, and the others, which are at least half a second apart. On the wire they look the same. [fits] says what else is known of the others.
     */
    fun apart(
        times: List<Long>,
        fits: (List<Long>) -> Boolean = { true },
    ): Apart {
        fun search(
            from: Int,
            consent: List<Long>,
            others: List<Long>,
        ): Apart? {
            val last = consent.lastOrNull() ?: 0
            if (from == times.size) return Apart(consent, others).takeIf { (times.lastOrNull() ?: 0) - last <= 6_000 && fits(others) }
            val t = times[from]
            if (t - last > 6_000) return null
            if (others.isEmpty() || t - others.last() >= 499) search(from + 1, consent, others + t)?.let { return it }
            return if (consent.isEmpty() || t - last >= 3_999) search(from + 1, consent + t, others) else null
        }
        return checkNotNull(search(0, emptyList(), emptyList())) { "a check is too near to another: $times" }
    }
}

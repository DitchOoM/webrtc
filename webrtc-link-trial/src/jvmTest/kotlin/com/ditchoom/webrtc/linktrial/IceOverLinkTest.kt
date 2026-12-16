@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.webrtc.linktrial

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceEvent
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class IceOverLinkTest {
    private val factory = BufferFactory.Default
    private val ms = 1_000_000L
    private fun v4(a: Int, b: Int, c: Int, d: Int, port: Int) =
        TransportAddress(IpAddress.V4(((a shl 24) or (b shl 16) or (c shl 8) or d).toUInt()), port.toUShort())

    private class Side(val host: IceHost, val candidates: List<IceCandidate>)

    private fun connected(h: IceHost) = h.state is IceConnectionState.Connected || h.state is IceConnectionState.Completed

    private fun scenario(
        aliceAddrs: List<TransportAddress>,
        bobAddrs: List<TransportAddress>,
        drop: (from: PeerKey, to: PeerKey, i: Int) -> Boolean = { _, _, _ -> false },
        latency: Long = 0L,
    ): Triple<IceHost, IceHost, VirtualNet> {
        val net = VirtualNet(latency)
        net.dropRule = drop
        val alice = IceHost(IceRole.Controlling, 1)
        val bob = IceHost(IceRole.Controlled, 2)
        val sim = Sim(net)
        val t0 = Nanos(0)
        val ac = aliceAddrs.map { IceCandidate.host(it) }
        val bc = bobAddrs.map { IceCandidate.host(it) }
        for (c in ac) sim.add(Pump(net.link(c.base.toPeerKey(), factory), alice.socket(c.base.toPeerKey()), factory))
        for (c in bc) sim.add(Pump(net.link(c.base.toPeerKey(), factory), bob.socket(c.base.toPeerKey()), factory))
        for (c in ac) alice.post(IceEvent.AddLocalCandidate(c), t0)
        for (c in bc) bob.post(IceEvent.AddLocalCandidate(c), t0)
        alice.post(IceEvent.SetRemoteCredentials(bob.agent.localCredentials), t0)
        bc.forEach { alice.post(IceEvent.AddRemoteCandidate(it), t0) }
        bob.post(IceEvent.SetRemoteCredentials(alice.agent.localCredentials), t0)
        ac.forEach { bob.post(IceEvent.AddRemoteCandidate(it), t0) }
        sim.runUntil(30_000 * ms) { connected(alice) && connected(bob) }
        return Triple(alice, bob, net)
    }

    @Test
    fun twoAgentsConnectHostToHostOverVirtualLinks() {
        val (alice, bob, _) = scenario(listOf(v4(10, 0, 0, 1, 4000)), listOf(v4(10, 0, 0, 2, 5000)))
        assertTrue(connected(alice), "alice ${alice.state}")
        assertTrue(connected(bob), "bob ${bob.state}")
        val ap = alice.path as IcePath.Nominated
        val bp = bob.path as IcePath.Nominated
        assertEquals(ap.pair.local.base, bp.pair.remote.address)
        assertEquals(ap.pair.remote.address, bp.pair.local.base)
    }

    @Test
    fun severalLocalSocketsTheFirstPairIsBlackholedSoTheSecondSocketCarries() {
        // Alice and Bob each have two sockets. Everything between the first two sockets is lost (a filtered path), so
        // ICE has to find the pair on the second sockets, and every datagram must name the socket it arrived on.
        val a1 = v4(10, 0, 0, 1, 4000); val a2 = v4(10, 0, 1, 1, 4001)
        val b1 = v4(10, 0, 0, 2, 5000); val b2 = v4(10, 0, 1, 2, 5001)
        val blocked = setOf(a1.toPeerKey(), b1.toPeerKey())
        val (alice, bob, _) = scenario(listOf(a1, a2), listOf(b1, b2), drop = { f, t, _ -> f in blocked && t in blocked })
        assertTrue(connected(alice) && connected(bob), "alice ${alice.state} bob ${bob.state}")
        val ap = (alice.path as IcePath.Nominated).pair
        // The nominated pair is not the blackholed one (the flat net still lets a2<->b1 and a1<->b2 through).
        assertTrue(!(ap.local.base == a1 && ap.remote.address == b1), "nominated the blackholed pair")
        // Per-packet local address: each datagram names the socket it arrived on, and the nominated pair's local socket
        // saw traffic from the nominated remote.
        assertTrue(alice.receivedOnLocal.any { it.first == ap.local.base.toPeerKey() && it.second == ap.remote.address.toPeerKey() })
        assertTrue(alice.receivedOnLocal.none { it.first == a1.toPeerKey() && it.second == b1.toPeerKey() })
    }

    @Test
    fun connectsThroughLossOfTheFirstChecks() {
        // The first six datagrams on the net are lost: retransmission on the injected clock must carry ICE through.
        val (alice, bob, net) = scenario(listOf(v4(10, 0, 0, 1, 4000)), listOf(v4(10, 0, 0, 2, 5000)), drop = { _, _, i -> i < 6 })
        assertTrue(connected(alice) && connected(bob), "alice ${alice.state} bob ${bob.state} t=${net.now.raw / ms}ms")
        assertTrue(net.now.raw > 0)
    }

    @Test
    fun connectsWithLatencyAndNominationAgreesOnBothSides() {
        val (alice, bob, _) = scenario(listOf(v4(10, 0, 0, 1, 4000)), listOf(v4(10, 0, 0, 2, 5000)), latency = 40 * ms)
        assertNotNull((alice.path as? IcePath.Nominated)?.pair)
        assertEquals((alice.path as IcePath.Nominated).pair.local.base, (bob.path as IcePath.Nominated).pair.remote.address)
    }
}

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.NatProfile
import com.ditchoom.datagramsim.NatSite
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.CandidatePair
import com.ditchoom.webrtc.ice.CandidateType
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * ICE traversal across the NAT behaviours of RFC 4787 and across address families, on the virtual net: two sessions whose peers sit
 * behind NAT sites (or on routed IPv6 with a firewall), with a STUN server and a TURN server on the public segment. The assertions are
 * on the selected pair: which kinds of candidates carried the connection.
 */
class NatTraversalTest {
    private val factory = BufferFactory.Default

    private class Topology(
        val net: VirtualIceNetwork,
    )

    private fun v4(
        a: Int,
        b: Int,
        c: Int,
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((a shl 24) or (b shl 16) or (c shl 8) or d).toUInt()), port.toUShort())

    private fun v6(
        group: Int,
        host: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V6((0xFD00uL shl 48) or group.toULong(), host.toULong()), port.toUShort())

    /** A global unicast address (2001:db8::/32): unlike a unique local one, it out-ranks IPv4 (RFC 6724). */
    private fun gua(
        group: Int,
        host: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V6((0x20010DB8uL shl 32) or group.toULong(), host.toULong()), port.toUShort())

    private val stun4 = v4(203, 0, 113, 2, 3478)
    private val turn4 = v4(203, 0, 113, 9, 3478)
    private val relays4 = (0 until 4).map { v4(203, 0, 113, 9, 50_000 + it) }
    private val stun6 = v6(0x9000, 2, 3478)
    private val turn6 = v6(0x9000, 9, 3478)
    private val relays6 = (0 until 4).map { v6(0x9000, 9, 50_000 + it) }

    private fun TestScope.publicNet(v6Servers: Boolean): VirtualIceNetwork {
        val net = VirtualIceNetwork(factory) { testScheduler.currentTime * 1_000_000 }
        val (stun, turn, relays) = if (v6Servers) Triple(stun6, turn6, relays6) else Triple(stun4, turn4, relays4)
        net.serve(backgroundScope, StunServerMachine(), factory, stun)
        net.serve(
            backgroundScope,
            TurnServerMachine(turn.toPeerKey(), relays.map { it.toPeerKey() }, factory, mapOf("ice" to "s3cret")),
            factory,
            turn,
            *relays.toTypedArray(),
        )
        return net
    }

    private fun gather(
        hosts: List<TransportAddress>,
        stun: TransportAddress?,
        turn: TransportAddress,
    ) = IceGatheringPolicy {
        GatherPlan(hosts, listOfNotNull(stun), listOf(TurnServer(turn, "ice", "s3cret")))
    }

    private suspend fun connect(
        scope: TestScope,
        alice: IceNetwork,
        aliceGathering: IceGatheringPolicy,
        bob: IceNetwork,
        bobGathering: IceGatheringPolicy,
    ): CandidatePair {
        val a = session(scope.backgroundScope, alice, aliceGathering)
        val b = session(scope.backgroundScope, bob, bobGathering)
        scope.backgroundScope.launch { b.hearAll(a.localIceCandidates) }
        scope.backgroundScope.launch { a.hearAll(b.localIceCandidates) }
        val offer = a.createOffer().orFail().sdp
        a.setLocalDescription(SdpType.Offer, offer).orFail()
        b.setRemoteDescription(SdpType.Offer, offer).orFail()
        val answer = b.createAnswer().orFail().sdp
        b.setLocalDescription(SdpType.Answer, answer).orFail()
        a.setRemoteDescription(SdpType.Answer, answer).orFail()
        for (side in listOf(a, b)) {
            val state =
                withTimeout(
                    120_000,
                ) { side.connectionState.first { it is PeerConnectionState.Connected || it is PeerConnectionState.Failed } }
            assertIs<PeerConnectionState.Connected>(state, "connected: $state")
        }
        delay(SETTLED) // the first pair that works carries until the better ones have been tried
        val connected = assertIs<PeerConnectionState.Connected>(a.connectionState.value)
        return assertIs<SelectedPath.Known>(connected.path).pair
    }

    private fun CandidatePair.traversesRelay() = local.type == CandidateType.Relayed || remote.type == CandidateType.Relayed

    private suspend fun TestScope.behind(
        aliceProfile: NatProfile,
        bobProfile: NatProfile,
    ): CandidatePair {
        val net = publicNet(v6Servers = false)
        val alice = NatSite(net, v4(203, 0, 113, 10, 0).ip, aliceProfile, factory)
        val bob = NatSite(net, v4(203, 0, 113, 20, 0).ip, bobProfile, factory)
        return connect(
            this,
            alice,
            gather(listOf(v4(10, 0, 0, 2, 5000)), stun4, turn4),
            bob,
            gather(listOf(v4(10, 0, 1, 2, 5000)), stun4, turn4),
        )
    }

    @Test
    fun twoFullConeNatsMeetOnTheirServerReflexiveAddressesAndNothingIsRelayed() =
        sessionTest {
            val pair = behind(NatProfile.FullCone, NatProfile.FullCone)
            assertFalse(pair.traversesRelay(), "the hosts sit on isolated LANs and the mappings are endpoint independent: $pair")
            assertEquals(CandidateType.ServerReflexive, pair.remote.type, "the peer is reached on its server-reflexive address")
        }

    @Test
    fun twoPortRestrictedConesPunchHolesAndNothingIsRelayed() =
        sessionTest {
            val pair = behind(NatProfile.PortRestrictedCone, NatProfile.PortRestrictedCone)
            assertFalse(pair.traversesRelay(), "both mappings are endpoint independent, so the checks punch through: $pair")
        }

    @Test
    fun twoAddressRestrictedConesMeetWithoutARelay() =
        sessionTest {
            val pair = behind(NatProfile.AddressRestrictedCone, NatProfile.AddressRestrictedCone)
            assertFalse(pair.traversesRelay(), "endpoint-independent mapping, address filtering: the checks open the way: $pair")
        }

    @Test
    fun theSameScenarioSelectsTheSamePairEveryTime() {
        // The replay precondition: nothing in the run is drawn from the clock or the system, so a scenario gives the same pair twice.
        var first: CandidatePair? = null
        var second: CandidatePair? = null
        sessionTest { first = behind(NatProfile.FullCone, NatProfile.FullCone) }
        sessionTest { second = behind(NatProfile.FullCone, NatProfile.FullCone) }
        assertEquals(first!!.local.address, second!!.local.address)
        assertEquals(first!!.remote.address, second!!.remote.address)
    }

    @Test
    fun twoSymmetricNatsConnectOnlyThroughARelay() =
        sessionTest {
            val pair = behind(NatProfile.Symmetric, NatProfile.Symmetric)
            assertTrue(pair.traversesRelay(), "srflx is per destination and filtered at both ends, so only a relay bridges: $pair")
        }

    @Test
    fun aSymmetricNatAgainstAPortRestrictedConeFallsBackToTheRelay() =
        sessionTest {
            val pair = behind(NatProfile.Symmetric, NatProfile.PortRestrictedCone)
            assertTrue(pair.traversesRelay(), "the symmetric side's srflx is useless to the other one: $pair")
        }

    @Test
    fun aFirewallThatBlocksTheDirectIpv6PathForcesTheIpv6RelayAndTheWholePairStaysOnIpv6() =
        sessionTest {
            val net = publicNet(v6Servers = true)
            val a = v6(0x31, 0x100, 5000)
            val b = v6(0x32, 0x100, 5000)
            val keyA = a.toPeerKey()
            val keyB = b.toPeerKey()
            net.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> (from == keyA && to == keyB) || (from == keyB && to == keyA) }
            val pair = connect(this, net, gather(listOf(a), stun6, turn6), net, gather(listOf(b), stun6, turn6))
            assertTrue(pair.traversesRelay(), "a firewall-forced relay: the pair has a relayed end: $pair")
            assertIs<IpAddress.V6>(pair.local.address.ip, "the local end is IPv6")
            assertIs<IpAddress.V6>(pair.remote.address.ip, "and so is the remote end")
        }

    @Test
    fun routedIpv6HostsConnectDirectlyWithNoRelay() =
        sessionTest {
            val net = publicNet(v6Servers = true)
            val pair =
                connect(
                    this,
                    net,
                    gather(listOf(v6(0x31, 0x100, 5000)), stun6, turn6),
                    net,
                    gather(listOf(v6(0x32, 0x100, 5000)), stun6, turn6),
                )
            assertFalse(pair.traversesRelay(), "routed IPv6 has no NAT: $pair")
            assertIs<IpAddress.V6>(pair.local.address.ip)
        }

    @Test
    fun aDualStackSessionPrefersIpv6WhenItWorks() =
        sessionTest {
            val net = publicNet(v6Servers = false)
            val pair =
                connect(
                    this,
                    net,
                    gather(listOf(v4(10, 0, 0, 1, 4000), gua(0x31, 0x100, 5000)), null, turn4),
                    net,
                    gather(listOf(v4(10, 0, 0, 2, 5000), gua(0x32, 0x100, 5000)), null, turn4),
                )
            assertIs<IpAddress.V6>(pair.local.address.ip, "a dual-stack agent nominates the IPv6 pair: $pair")
        }

    @Test
    fun aBrokenIpv6PathFallsBackToTheIpv4PairThroughTheNats() =
        sessionTest {
            val net = publicNet(v6Servers = false)
            val v6a = v6(0x31, 0x100, 5000)
            val v6b = v6(0x32, 0x100, 5000)
            val keyA = v6a.toPeerKey()
            val keyB = v6b.toPeerKey()
            net.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from == keyA || from == keyB || to == keyA || to == keyB }
            val alice = NatSite(net, v4(203, 0, 113, 10, 0).ip, NatProfile.FullCone, factory)
            val bob = NatSite(net, v4(203, 0, 113, 20, 0).ip, NatProfile.FullCone, factory)
            val pair =
                connect(
                    this,
                    alice,
                    gather(listOf(v6a, v4(10, 0, 0, 2, 5000)), stun4, turn4),
                    bob,
                    gather(listOf(v6b, v4(10, 0, 1, 2, 5000)), stun4, turn4),
                )
            assertIs<IpAddress.V4>(pair.remote.address.ip, "the unusable IPv6 pair is abandoned for the working IPv4 path: $pair")
            assertEquals(CandidateType.ServerReflexive, pair.remote.type, "the working path is server-reflexive through the full-cone NAT")
        }

    private companion object {
        /** Virtual milliseconds in which every pair has been tried. */
        const val SETTLED = 5_000L
    }
}

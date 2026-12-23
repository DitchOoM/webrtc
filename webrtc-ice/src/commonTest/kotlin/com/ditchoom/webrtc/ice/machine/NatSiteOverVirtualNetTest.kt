@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.NatFiltering
import com.ditchoom.datagramsim.NatMapping
import com.ditchoom.datagramsim.NatProfile
import com.ditchoom.datagramsim.NatSite
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.serveOn
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.ReflexiveAnswer
import com.ditchoom.webrtc.ice.ReflexiveMachine
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

/**
 * The NAT of the test support (RFC 4787) on the virtual net and its clock: what mapping a host gets per destination and which
 * remotes the filter lets back in. A host learns its mapped address the way ICE does, from a STUN server, so the production
 * reflexive machine is the probe. Nothing is drawn and nothing sleeps: the clock is the test scheduler's.
 */
class NatSiteOverVirtualNetTest {
    private val factory = BufferFactory.Default

    private fun v4(
        a: Int,
        b: Int,
        c: Int,
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((a shl 24) or (b shl 16) or (c shl 8) or d).toUInt()), port.toUShort())

    private val stunA = v4(203, 0, 113, 2, 3478)
    private val stunB = v4(203, 0, 113, 3, 3478)
    private val sameIpOtherPort = v4(203, 0, 113, 2, 3479)
    private val otherIp = v4(203, 0, 113, 77, 4000)
    private val publicOne = IpAddress.V4((203u shl 24) or (113u shl 8) or 10u)
    private val publicTwo = IpAddress.V4((203u shl 24) or (113u shl 8) or 20u)

    /** The layer above: sends what it is told to whoever it is told, and keeps what arrives. */
    private class Talker(
        private val local: PeerKey,
    ) : DatagramMachine {
        val received = ArrayList<Pair<PeerKey, ByteArray>>()
        private val queued = ArrayDeque<Pair<PeerKey, ByteArray>>()

        fun send(
            to: TransportAddress,
            bytes: ByteArray,
        ) {
            queued.addLast(to.toPeerKey() to bytes)
        }

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            val from = d.from
            val payload = d.payload
            received += from to payload.readByteArray(payload.remaining()).copyOf()
        }

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            while (queued.isNotEmpty()) {
                val (to, bytes) = queued.first()
                val room = out.buffer(local)
                if (room.remaining() < bytes.size) break
                room.writeBytes(bytes, 0, bytes.size)
                if (out.cut(to) == Put.Full) break
                queued.removeFirst()
            }
            return DatagramWake.Idle
        }
    }

    private inner class Node(
        scope: CoroutineScope,
        network: IceNetwork,
        val local: TransportAddress,
    ) {
        val talker = Talker(local.toPeerKey())
        private val reflexive = ReflexiveMachine(talker, factory)
        private val loop: DatagramLoop = network.serveOn(scope, reflexive, factory, local)
        val mapped = HashMap<TransportAddress, TransportAddress>() // server to the address it saw

        suspend fun learn(server: TransportAddress) {
            loop.post(LoopCommand { _, _ -> reflexive.ask(local.toPeerKey(), server.toPeerKey()) })
            delay(5_000)
            loop.post(
                LoopCommand { _, _ ->
                    reflexive.drain { if (it is ReflexiveAnswer.Mapped) mapped[it.server.toTransportAddress()] = it.mapped }
                },
            )
            delay(1)
        }

        suspend fun send(
            to: TransportAddress,
            vararg bytes: Byte,
        ) {
            loop.post(LoopCommand { _, _ -> talker.send(to, bytes) })
            delay(1_000)
        }
    }

    private fun TestScope.net() = VirtualIceNetwork(factory) { currentTime * 1_000_000 }

    private fun TestScope.servers(net: VirtualIceNetwork) {
        net.serveOn(backgroundScope, StunServerMachine(), factory, stunA)
        net.serveOn(backgroundScope, StunServerMachine(), factory, stunB)
    }

    @Test
    fun aConeNatGivesOneExternalAddressForEveryDestination() =
        runTest {
            val net = net()
            servers(net)
            val site = NatSite(net, publicOne, NatProfile.FullCone, factory)
            val a = Node(backgroundScope, site, v4(10, 0, 0, 2, 5000))
            a.learn(stunA)
            a.learn(stunB)
            assertEquals(a.mapped.getValue(stunA), a.mapped.getValue(stunB), "endpoint independent mapping: one port for all")
            assertEquals(publicOne, a.mapped.getValue(stunA).ip)
        }

    @Test
    fun aSymmetricNatGivesAnotherExternalPortForEveryDestination() =
        runTest {
            val net = net()
            servers(net)
            val site = NatSite(net, publicOne, NatProfile.Symmetric, factory)
            val a = Node(backgroundScope, site, v4(10, 0, 0, 2, 5000))
            a.learn(stunA)
            a.learn(stunB)
            assertNotEquals(a.mapped.getValue(stunA), a.mapped.getValue(stunB), "address and port dependent mapping: one per destination")
            assertEquals(2, site.mapped.size)
        }

    @Test
    fun anAddressDependentMappingSharesAPortAcrossPortsOfOneAddressOnly() =
        runTest {
            val net = net()
            servers(net)
            net.serveOn(backgroundScope, StunServerMachine(), factory, sameIpOtherPort)
            val site = NatSite(net, publicOne, NatProfile(NatMapping.AddressDependent, NatFiltering.AddressDependent), factory)
            val a = Node(backgroundScope, site, v4(10, 0, 0, 2, 5000))
            a.learn(stunA)
            a.learn(sameIpOtherPort)
            a.learn(stunB)
            assertEquals(a.mapped.getValue(stunA), a.mapped.getValue(sameIpOtherPort))
            assertNotEquals(a.mapped.getValue(stunA), a.mapped.getValue(stunB))
        }

    private suspend fun TestScope.admitted(profile: NatProfile): Set<TransportAddress> {
        val net = net()
        servers(net)
        net.serveOn(backgroundScope, StunServerMachine(), factory, sameIpOtherPort)
        val site = NatSite(net, publicOne, profile, factory)
        val a = Node(backgroundScope, site, v4(10, 0, 0, 2, 5000))
        a.learn(stunA)
        val mapped = a.mapped.getValue(stunA)
        val same = Node(backgroundScope, net, v4(203, 0, 113, 2, 3480))
        val other = Node(backgroundScope, net, otherIp)
        same.send(mapped, 1)
        other.send(mapped, 2)
        val got =
            a.talker.received
                .map { it.first.toTransportAddress() }
                .toSet()
        return got
    }

    @Test
    fun aFullConeLetsAnyoneInOnceTheHostHasSentOut() =
        runTest {
            val got = admitted(NatProfile.FullCone)
            assertEquals(setOf(v4(203, 0, 113, 2, 3480), otherIp), got)
        }

    @Test
    fun anAddressRestrictedNatAdmitsAnotherPortOfAnAddressTheHostSentToAndNothingElse() =
        runTest {
            val got = admitted(NatProfile.AddressRestrictedCone)
            assertEquals(setOf(v4(203, 0, 113, 2, 3480)), got)
        }

    @Test
    fun aPortRestrictedNatAdmitsOnlyTheExactAddressAndPortTheHostSentTo() =
        runTest {
            assertEquals(emptySet(), admitted(NatProfile.PortRestrictedCone))
            assertEquals(emptySet(), admitted(NatProfile.Symmetric))
        }

    @Test
    fun aPrivateAddressOfAnotherSegmentHasNoRoute() =
        runTest {
            val net = net()
            val one = NatSite(net, publicOne, NatProfile.FullCone, factory)
            val two = NatSite(net, publicTwo, NatProfile.FullCone, factory)
            val a = Node(backgroundScope, one, v4(10, 0, 0, 2, 5000))
            val b = Node(backgroundScope, two, v4(10, 0, 1, 2, 5000))
            a.send(b.local, 1, 2, 3)
            b.send(a.local, 4)
            assertTrue(
                b.talker.received.isEmpty() && a.talker.received.isEmpty(),
                "a private segment is not reachable but through the public net",
            )
            assertTrue(one.mapped.isEmpty() && two.mapped.isEmpty(), "and nothing was mapped for it")
        }

    @Test
    fun twoPortRestrictedNatsLetTwoHostsThroughOnceBothSentToTheOthersMappedAddress() =
        runTest {
            val net = net()
            servers(net)
            val one = NatSite(net, publicOne, NatProfile.PortRestrictedCone, factory)
            val two = NatSite(net, publicTwo, NatProfile.PortRestrictedCone, factory)
            val a = Node(backgroundScope, one, v4(10, 0, 0, 2, 5000))
            val b = Node(backgroundScope, two, v4(10, 0, 1, 2, 5000))
            a.learn(stunA)
            b.learn(stunA)
            val mappedA = a.mapped.getValue(stunA)
            val mappedB = b.mapped.getValue(stunA)

            a.send(mappedB, 1) // opens A's filter for B; B's NAT has not heard of A: dropped
            assertTrue(b.talker.received.isEmpty(), "the first datagram dies at the other NAT")
            b.send(mappedA, 2) // B's NAT now lets A in; A's NAT knows B: delivered
            assertEquals(
                listOf<Byte>(2),
                a.talker.received
                    .single()
                    .second
                    .toList(),
            )
            a.send(mappedB, 3)
            assertEquals(
                listOf<Byte>(3),
                b.talker.received
                    .single()
                    .second
                    .toList(),
                "and now both ways are open",
            )
        }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.ice.TurnFailure
import com.ditchoom.webrtc.ice.TurnMachine
import com.ditchoom.webrtc.ice.TurnMaintenance
import com.ditchoom.webrtc.ice.TurnState
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The layer above a [TurnMachine]: writes from the relayed end to a peer, and keeps what arrives on it. */
private class RelayUser : DatagramMachine {
    lateinit var turn: TurnMachine

    class Arrival(
        val from: PeerKey,
        val on: PeerKey,
        val bytes: ByteArray,
    )

    val received = ArrayList<Arrival>()
    val epochs = ArrayList<PathEpoch>()
    val lost = ArrayList<PeerKey>()
    private val queued = ArrayDeque<Pair<PeerKey, ByteArray>>()

    fun send(
        to: PeerKey,
        bytes: ByteArray,
    ) {
        queued.addLast(to to bytes)
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val on = d.on
        val payload = d.payload
        received += Arrival(from, on, payload.readByteArray(payload.remaining()).copyOf())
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
    ) {
        lost += on
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val relayed = turn.relayedKey
        if (relayed == PeerKey.Unknown) return DatagramWake.Idle
        val epoch = out.pathEpoch(relayed)
        if (epochs.lastOrNull() != epoch) epochs += epoch
        while (queued.isNotEmpty()) {
            val (to, bytes) = queued.first()
            val room = out.buffer(relayed)
            if (room.remaining() < bytes.size) break
            room.writeBytes(bytes, 0, bytes.size)
            if (out.cut(to) == Put.Full) break // not now: permission or channel not there yet
            queued.removeFirst()
        }
        return if (queued.isEmpty()) DatagramWake.Idle else DatagramWake.at(Nanos(now.raw + 20 * MS))
    }
}

class TurnMachineOverVirtualNetTest {
    private val factory = BufferFactory.Default
    private val clientEnd = PeerKey.v4(4000, 0x0A000001L)
    private val serverEnd = PeerKey.v4(3478, 0x0A000009L)
    private val relay0 = PeerKey.v4(50000, 0x0A000009L)
    private val relay1 = PeerKey.v4(50001, 0x0A000009L)
    private val peerEnd = PeerKey.v4(6000, 0x0A000102L)

    /** The same IP address as [peerEnd], another port. */
    private val peerEnd2 = PeerKey.v4(6001, 0x0A000102L)

    private inner class World(
        val net: VirtualDatagramNet,
        val user: RelayUser,
        val turn: TurnMachine,
        val server: TurnServerMachine,
        val peer: PayloadPeer,
        val peer2: PayloadPeer,
        val clientHost: DatagramHost,
        val serverHost: DatagramHost,
        val peerHost: DatagramHost,
        val peer2Host: DatagramHost,
        val clientLink: com.ditchoom.io.testkit.datagram.VirtualDatagramLink,
    ) {
        val hosts get() = listOf(clientHost, serverHost, peerHost, peer2Host)

        fun run(
            limitMillis: Long = 300_000,
            done: () -> Boolean,
        ): Boolean = net.run(hosts, limit = Nanos(net.now.raw + limitMillis * MS), done = done)

        fun runFor(millis: Long) {
            val until = net.now.raw + millis * MS
            net.run(hosts, limit = Nanos(until)) { net.now.raw >= until }
        }

        val allocated get() = turn.state is TurnState.Allocated
    }

    private fun world(
        password: String = "secret",
        maintenance: TurnMaintenance = TurnMaintenance.Renewing(),
        latencyMillis: Long = 5,
    ): World {
        val net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)
        val user = RelayUser()
        val turn =
            TurnMachine(
                upper = user,
                local = clientEnd,
                server = serverEnd,
                username = "alice",
                password = password,
                factory = factory,
                random = Random(11),
                maintenance = maintenance,
            )
        user.turn = turn
        val server = TurnServerMachine(serverEnd, listOf(relay0, relay1), factory, mapOf("alice" to "secret"))
        val peer = PayloadPeer(peerEnd, relay0)
        val clientLink = net.link(clientEnd)
        val clientHost = DatagramHost(turn, factory).also { it.add(clientEnd, clientLink) }
        val serverHost =
            DatagramHost(server, factory).also {
                it.add(serverEnd, net.link(serverEnd))
                it.add(relay0, net.link(relay0))
                it.add(relay1, net.link(relay1))
            }
        val peerHost = DatagramHost(peer, factory).also { it.add(peerEnd, net.link(peerEnd)) }
        val peer2 = PayloadPeer(peerEnd2, relay0)
        val peer2Host = DatagramHost(peer2, factory).also { it.add(peerEnd2, net.link(peerEnd2)) }
        return World(net, user, turn, server, peer, peer2, clientHost, serverHost, peerHost, peer2Host, clientLink)
    }

    /** Nothing says that the network is back, and a peer behind a strict router has no other way: the server is asked each four seconds at most. */
    @Test
    fun theServerIsAskedSoonAfterTheNetworkIsBack() {
        for (dead in listOf(8_000L, 16_000L, 20_000L)) {
            val w = world()
            w.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> w.net.now.raw < dead * MS }
            w.turn.allocate()
            assertTrue(w.run { w.allocated }, "$dead: ${w.turn.state}")
            assertTrue(w.net.now.raw <= (dead + 4_100) * MS, "$dead: allocated after ${w.net.now.raw / MS}")
        }
    }

    /** The same for the permission of a peer: without it nothing of the peer's comes through the relay, and nobody else asks for it again. */
    @Test
    fun aPermissionIsAskedForAgainSoonAfterTheNetworkIsBack() {
        for (dead in listOf(8_000L, 16_000L, 20_000L)) {
            val w = world()
            w.turn.allocate()
            assertTrue(w.run { w.allocated })
            val back = w.net.now.raw + dead * MS
            w.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> w.net.now.raw < back }
            assertTrue(w.turn.permit(peerEnd))
            assertTrue(w.run { w.server.permissionsInstalled > 0 }, "$dead: the server heard of no peer")
            assertTrue(w.net.now.raw <= back + 4_100 * MS, "$dead: permitted ${(w.net.now.raw - back) / MS} ms after the network was back")
        }
    }

    @Test
    fun allocateAnswersTheChallengeAndTheRelayedAddressBecomesTheEndTheLayerAboveWritesFrom() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated }, "state ${w.turn.state}")
        assertEquals(relay0, w.turn.relayedKey)
        assertEquals(1, w.server.allocationsMade)
        assertEquals(2, w.server.requestsSeen, "the unauthenticated Allocate, then the one with the credential")
    }

    @Test
    fun theFirstRequestsAreLostAndTheAllocateRetransmitsOnTheMachineClock() {
        val w = world()
        w.net.dropRule = VirtualDatagramNet.DropRule { _, _, index -> index < 4 }
        w.turn.allocate()
        assertTrue(w.run { w.allocated }, "state ${w.turn.state} at ${w.net.now.raw / MS} ms")
        assertTrue(w.net.now.raw >= 1_000 * MS, "retransmissions wait out the RTO, they do not spin")
    }

    @Test
    fun aWrongPasswordIsRejectedAfterTheChallengeRoundsAndNothingIsAllocated() {
        val w = world(password = "wrong")
        w.turn.allocate()
        assertTrue(w.run { w.turn.state is TurnState.Failed })
        val failed = (w.turn.state as TurnState.Failed).why
        assertIs<TurnFailure.Rejected>(failed)
        assertEquals(401, failed.error.code)
        assertEquals(0, w.server.allocationsMade)
    }

    @Test
    fun traffic_goesBothWaysAfterThePermission_andAChannelCarriesItOnceBound() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated })
        w.user.send(peerEnd, byteArrayOf(1, 2, 3))
        assertTrue(w.run { w.peer.received.size == 1 }, "state ${w.turn.state}")
        assertEquals(
            listOf<Byte>(1, 2, 3),
            w.peer.received
                .single()
                .bytes
                .toList(),
        )
        assertEquals(1, w.server.permissionsInstalled, "the permission was installed before the first datagram went")
        assertTrue(w.server.indicationsIn >= 1, "until the channel is bound, a Send indication carries it")

        w.peer.send(byteArrayOf(9, 8))
        assertTrue(w.run { w.user.received.size == 1 })
        assertEquals(
            peerEnd,
            w.user.received
                .single()
                .from,
        )
        assertEquals(
            relay0,
            w.user.received
                .single()
                .on,
            "the layer above is told it arrived on the relayed end",
        )
        assertEquals(
            listOf<Byte>(9, 8),
            w.user.received
                .single()
                .bytes
                .toList(),
        )

        assertTrue(w.run { w.server.channelsBound == 1 })
        for (i in 0 until 5) w.user.send(peerEnd, byteArrayOf(i.toByte()))
        assertTrue(w.run { w.peer.received.size == 6 })
        assertTrue(w.server.channelDataIn >= 1, "bound: ChannelData with a four byte header")
        assertEquals(
            listOf<Byte>(0, 1, 2, 3, 4),
            w.peer.received
                .drop(1)
                .map { it.bytes.single() },
        )

        w.peer.send(byteArrayOf(7))
        assertTrue(w.run { w.user.received.size == 2 })
        assertTrue(w.server.channelDataOut >= 1, "the server answers a bound peer with ChannelData too")
    }

    @Test
    fun refreshAndPermissionRenewalKeepTheAllocationPastItsLifetime_andWithoutThemTheServerDropsIt() {
        val kept = world()
        kept.turn.allocate()
        assertTrue(kept.run { kept.allocated })
        kept.user.send(peerEnd, byteArrayOf(1))
        assertTrue(kept.run { kept.peer.received.size == 1 })
        kept.runFor(1_500_000)
        assertTrue(kept.allocated, "state ${kept.turn.state}")
        assertEquals(1, kept.server.live)
        assertTrue(kept.server.refreshes >= 2, "refreshes ${kept.server.refreshes}")
        kept.user.send(peerEnd, byteArrayOf(2))
        assertTrue(kept.run { kept.peer.received.size == 2 }, "the permission and channel were renewed too")

        val lapsed = world(maintenance = TurnMaintenance.None)
        lapsed.turn.allocate()
        assertTrue(lapsed.run { lapsed.allocated })
        lapsed.runFor(700_000)
        assertEquals(0, lapsed.server.live, "the same run with no renewal loses the allocation: the refresh is what keeps it")
    }

    @Test
    fun aNonceThatWentStaleIsReadFromTheAnswerAndTheRefreshIsSentAgain() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated })
        w.server.rotateNonce()
        w.runFor(700_000)
        assertTrue(w.allocated, "state ${w.turn.state}")
        assertEquals(1, w.server.live)
        assertTrue(w.server.refreshes >= 1)
    }

    @Test
    fun aRealmThatChangedUnderALiveAllocationIsAnsweredByDerivingTheKeyAgain() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated })
        assertEquals(0, w.server.refreshes)
        w.server.rotateRealm("turn.rotated")
        w.runFor(1_500_000)
        assertEquals(1, w.server.realmRotations)
        assertTrue(w.server.staleRealmChallenges >= 1, "a request signed under the old realm was refused: ${w.server.staleRealmChallenges}")
        assertTrue(w.allocated, "state ${w.turn.state}")
        assertEquals(1, w.server.live)
        assertTrue(
            w.server.refreshes >= 2,
            "refreshes were granted after the rotation, which needs a key of the new realm: ${w.server.refreshes}",
        )
    }

    @Test
    fun releaseGivesTheAllocationBack() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated })
        w.turn.release()
        assertTrue(w.run { w.turn.state == TurnState.Released })
        assertEquals(1, w.server.deallocations)
        assertEquals(0, w.server.live)
    }

    @Test
    fun theRelayHasItsOwnEpochThatMovesWithTheRouteTheServerIsReachedOver() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated })
        w.user.send(peerEnd, byteArrayOf(1))
        assertTrue(w.run { w.peer.received.size == 1 })
        val before = w.user.epochs.last()
        w.clientLink.changeRoute(1200)
        w.user.send(peerEnd, byteArrayOf(2))
        assertTrue(w.run { w.peer.received.size == 2 })
        assertNotEquals(before, w.user.epochs.last(), "the layer above sees the move and starts its estimates again")
    }

    @Test
    fun aPermissionIsPerIpAddressNotPerAddressAndPort() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated })
        w.user.send(peerEnd, byteArrayOf(1))
        assertTrue(w.run { w.peer.received.size == 1 })
        assertEquals(1, w.server.permissionRequests)

        // Another port on the same address needs no permission request of its own.
        w.user.send(peerEnd2, byteArrayOf(2))
        assertTrue(w.run { w.peer2.received.size == 1 }, "state ${w.turn.state}")
        assertEquals(1, w.server.permissionRequests, "RFC 8656 section 9: the permission covers the IP address, whatever the port")

        // And the peer's other port is heard on the relay without a request either.
        w.peer2.send(byteArrayOf(5))
        assertTrue(w.run { w.user.received.size == 1 })
        assertEquals(
            peerEnd2,
            w.user.received
                .single()
                .from,
        )
        assertEquals(1, w.server.permissionRequests)
        assertTrue(w.turn.refusals.isEmpty())
    }

    @Test
    fun aRefusedRefreshIsReportedToTheLayerAboveAndNoNewAddressIsAllocatedUntilItAsks() {
        val w = world()
        w.turn.allocate()
        assertTrue(w.run { w.allocated })
        val first = w.turn.relayedKey
        w.server.forgetAllocations()
        assertTrue(w.run(limitMillis = 1_500_000) { w.turn.state is TurnState.Failed }, "state ${w.turn.state}")
        assertIs<TurnFailure.Gone>((w.turn.state as TurnState.Failed).why)
        assertEquals(listOf(first), w.user.lost, "the layer above is told which end is gone")
        w.runFor(1_500_000)
        assertEquals(1, w.server.allocationsMade, "TURN does not allocate another address by itself")
        assertTrue(w.turn.state is TurnState.Failed)

        val epochBefore = w.user.epochs.lastOrNull()
        w.turn.allocate() // the layer above decided to gather again
        assertTrue(w.run { w.allocated }, "state ${w.turn.state}")
        assertEquals(2, w.server.allocationsMade)
        assertNotEquals(first, w.turn.relayedKey, "a new allocation is a new relayed address")
        w.user.send(peerEnd, byteArrayOf(3))
        assertTrue(w.run { w.peer.received.size == 1 }, "the new allocation carries traffic: permissions start again")
        assertNotEquals(epochBefore, w.user.epochs.last())
    }
}

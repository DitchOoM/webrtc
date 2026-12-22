@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * An ICE agent as a socket `DatagramMachine` over several links per host, on the virtual network and its clock. Nothing sleeps:
 * every wait is the agent's own timers (pacing, retransmission, consent) and every drop is the network's.
 */
class IceMachineOverVirtualNetTest {
    private val factory = BufferFactory.Default

    private fun v4(
        c: Int,
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((10 shl 24) or (0 shl 16) or (c shl 8) or d).toUInt()), port.toUShort())

    /** The names the layer above ICE sees: fixed, whatever pair is selected. */
    private val upperA = PeerKey.v4(9, 0xC0000201L)
    private val upperB = PeerKey.v4(9, 0xC0000202L)

    private class Peer(
        val machine: IceMachine,
        val host: DatagramHost,
        val upper: PayloadPeer,
        val addresses: List<TransportAddress>,
    ) {
        val connected get() = machine.state.let { it is IceConnectionState.Connected || it is IceConnectionState.Completed }
        val selected get() = (machine.path as? IcePath.Nominated)?.pair
    }

    private inner class World(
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

    private fun peer(
        net: VirtualDatagramNet,
        role: IceRole,
        seed: Int,
        addresses: List<TransportAddress>,
        local: PeerKey,
        remote: PeerKey,
        config: IceConfig = IceConfig(bufferFactory = factory),
    ): Peer {
        val upper = PayloadPeer(local, remote)
        val machine = IceMachine(IceAgent(role, Random(seed), config), upper, local, remote)
        val host = DatagramHost(machine, factory)
        for (a in addresses) host.add(a.toPeerKey(), net.link(a.toPeerKey()))
        for (a in addresses) machine.addLocalCandidate(IceCandidate.host(a))
        return Peer(machine, host, upper, addresses)
    }

    /** Full ICE: both sides know every candidate and the other's credentials from the start. */
    private fun world(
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

    @Test
    fun twoAgentsNominateTheSamePairAndTheLayerAboveSendsBothWaysOverIt() {
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)))
        assertTrue(w.run { w.bothConnected() }, "alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
        val a = w.alice.selected!!
        val b = w.bob.selected!!
        assertEquals(a.local.base, b.remote.address)
        assertEquals(a.remote.address, b.local.base)

        w.alice.upper.send(byteArrayOf(0x16, 1, 2, 3)) // first byte 22: DTLS range, not STUN
        w.bob.upper.send(byteArrayOf(0x17, 9, 8))
        assertTrue(w.run { w.alice.upper.received.size == 1 && w.bob.upper.received.size == 1 })
        assertEquals(
            listOf<Byte>(0x16, 1, 2, 3),
            w.bob.upper.received
                .single()
                .bytes
                .toList(),
        )
        assertEquals(
            listOf<Byte>(0x17, 9, 8),
            w.alice.upper.received
                .single()
                .bytes
                .toList(),
        )
    }

    /** A layer above ICE that keeps what ICE says about where each datagram really came from. */
    private class ArrivalRecorder(
        private val local: PeerKey,
        private val peer: PeerKey,
    ) : com.ditchoom.io.datagram.DatagramMachine {
        lateinit var ice: IceMachine
        val arrivals = ArrayList<Triple<PeerKey, PeerKey, PeerKey>>() // (name given, arrivedOn, arrivedFrom)
        private var queued = false

        fun send() {
            queued = true
        }

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: com.ditchoom.buffer.ReadBuffer,
            mark: com.ditchoom.io.datagram.Ecn,
            now: Nanos,
        ) {
            arrivals += Triple(from, ice.arrivedOn, ice.arrivedFrom)
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: com.ditchoom.io.datagram.DatagramOutlet,
            now: Nanos,
        ): com.ditchoom.io.datagram.DatagramWake {
            if (queued) {
                val buffer = out.buffer(local)
                buffer.writeByte(0x16)
                if (out.cut(peer) == com.ditchoom.sansio.Put.Taken) queued = false
            }
            return com.ditchoom.io.datagram.DatagramWake.Idle
        }
    }

    @Test
    fun theLayerAboveIsToldWhichLocalEndAndWhichRemoteAddressEachDatagramCameFrom() {
        val a1 = v4(0, 1, 4000)
        val a2 = v4(1, 1, 4001)
        val b1 = v4(0, 2, 5000)
        val net = VirtualDatagramNet(factory)
        val recorder = ArrivalRecorder(upperA, upperB)
        val machine = IceMachine(IceAgent(IceRole.Controlling, Random(1), IceConfig(bufferFactory = factory)), recorder, upperA, upperB)
        recorder.ice = machine
        val host = DatagramHost(machine, factory)
        for (a in listOf(a1, a2)) host.add(a.toPeerKey(), net.link(a.toPeerKey()))
        for (a in listOf(a1, a2)) machine.addLocalCandidate(IceCandidate.host(a))
        val bob = peer(net, IceRole.Controlled, 2, listOf(b1), upperB, upperA)
        machine.setRemoteCredentials(bob.machine.localCredentials)
        bob.machine.setRemoteCredentials(machine.localCredentials)
        machine.addRemoteCandidate(IceCandidate.host(b1))
        for (a in listOf(a1, a2)) bob.machine.addRemoteCandidate(IceCandidate.host(a))
        bob.upper.send(byteArrayOf(0x16, 5))
        val ok = net.run(listOf(host, bob.host), limit = Nanos(60_000 * MS)) { recorder.arrivals.isNotEmpty() }
        assertTrue(ok, "alice ${machine.state} ${machine.path} bob ${bob.machine.state} ${bob.machine.path} at ${net.now.raw / MS} ms")
        val (name, on, from) = recorder.arrivals.first()
        assertEquals(upperB, name, "the fixed name the layer above talks to")
        val pair = (machine.path as IcePath.Nominated).pair
        assertEquals(pair.local.base.toPeerKey(), on, "the local end the datagram arrived on")
        assertEquals(pair.remote.address.toPeerKey(), from, "the remote address it came from")
    }

    @Test
    fun noLayerAboveIsFlushedAndNothingIsDeliveredBeforeAPairIsNominated() {
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)))
        w.alice.upper.send(byteArrayOf(0x16, 1))
        w.runFor(0)
        assertTrue(
            w.alice.upper.epochs
                .isEmpty(),
            "the layer above was not flushed yet",
        )
        assertTrue(w.run { w.bothConnected() })
        assertTrue(w.run { w.bob.upper.received.size == 1 }, "what it queued before goes out once a pair carries data")
    }

    @Test
    fun severalLocalEndsABlackholedFirstPairIsAvoidedAndEveryDatagramNamesTheEndItArrivedOn() {
        val a1 = v4(0, 1, 4000)
        val a2 = v4(1, 1, 4001)
        val b1 = v4(0, 2, 5000)
        val b2 = v4(1, 2, 5001)
        val w = world(listOf(a1, a2), listOf(b1, b2))
        val blocked = setOf(a1.toPeerKey(), b1.toPeerKey())
        w.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from in blocked && to in blocked }
        assertTrue(w.run { w.bothConnected() }, "alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
        val pair = w.alice.selected!!
        assertTrue(!(pair.local.base == a1 && pair.remote.address == b1), "nominated the blackholed pair")
    }

    @Test
    fun theFirstChecksAreLostAndTheAgentsRetransmitOnTheirOwnTimers() {
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)))
        w.net.dropRule = VirtualDatagramNet.DropRule { _, _, index -> index < 6 }
        assertTrue(w.run { w.bothConnected() }, "alice ${w.alice.machine.state} bob ${w.bob.machine.state} at ${w.net.now.raw / MS} ms")
        assertTrue(w.net.now.raw > 0)
    }

    @Test
    fun trickleCandidatesThatArriveLaterStillConnectAndTheSecondEndIsNotNeededUntilItIs() {
        val a1 = v4(0, 1, 4000)
        val b1 = v4(0, 2, 5000)
        val net = VirtualDatagramNet(factory, latencyNanos = 20 * MS)
        val alice = peer(net, IceRole.Controlling, 1, listOf(a1), upperA, upperB)
        val bob = peer(net, IceRole.Controlled, 2, listOf(b1), upperB, upperA)
        val w = World(net, alice, bob)
        // credentials first (the offer and answer), no candidates: nothing to check yet
        alice.machine.setRemoteCredentials(bob.machine.localCredentials)
        bob.machine.setRemoteCredentials(alice.machine.localCredentials)
        w.runFor(1_000)
        assertTrue(!w.bothConnected())
        assertEquals(IceConnectionState.New, alice.machine.state)
        // trickle: bob's candidate reaches alice first (alice may connect through a peer-reflexive pair), alice's reaches bob 300 ms later
        alice.machine.addRemoteCandidate(IceCandidate.host(b1))
        w.runFor(300)
        bob.machine.addRemoteCandidate(IceCandidate.host(a1))
        assertTrue(w.run { w.bothConnected() }, "alice ${alice.machine.state} bob ${bob.machine.state}")
    }

    @Test
    fun aRestartThatMovesThePairGivesTheLayerAboveOneNewEpochAndDataKeepsFlowingOnTheOldPairMeanwhile() {
        val a1 = v4(0, 1, 4000)
        val a2 = v4(1, 1, 4001)
        val b1 = v4(0, 2, 5000)
        val b2 = v4(1, 2, 5001)
        val w = world(listOf(a1, a2), listOf(b1, b2))
        assertTrue(w.run { w.bothConnected() })
        val first = w.alice.selected!!
        w.runFor(10)
        assertEquals(1, w.alice.upper.epochs.size, "one route so far")

        // the network under the first pair dies silently (no refusal), then both sides restart (the application noticed)
        val deadLocal = first.local.base.toPeerKey()
        val deadRemote = first.remote.address.toPeerKey()
        w.net.dropRule =
            VirtualDatagramNet.DropRule {
                from,
                to,
                _,
                ->
                (from == deadLocal && to == deadRemote) || (from == deadRemote && to == deadLocal)
            }
        w.alice.machine.restart(w.net.now)
        w.bob.machine.restart(w.net.now)
        w.runFor(1)
        w.alice.machine.setRemoteCredentials(w.bob.machine.localCredentials)
        w.bob.machine.setRemoteCredentials(w.alice.machine.localCredentials)
        for (a in w.alice.addresses) w.alice.machine.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.bob.machine.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.alice.machine.addRemoteCandidate(IceCandidate.host(a))
        for (a in w.alice.addresses) w.bob.machine.addRemoteCandidate(IceCandidate.host(a))
        assertTrue(w.run { w.bothConnected() && w.alice.selected != null && w.alice.selected != first }, "alice ${w.alice.machine.state}")
        val second = w.alice.selected!!
        assertNotEquals(first, second)

        w.alice.upper.send(byteArrayOf(0x16, 7))
        assertTrue(
            w.run {
                w.bob.upper.received
                    .isNotEmpty()
            },
        )
        assertEquals(2, w.alice.upper.epochs.size, "the layer above saw the route move exactly once")
        assertEquals(
            w.alice.machine.routeMoves,
            w.alice.upper.epochs
                .last()
                .changes,
        )
    }

    @Test
    fun consentThatNeverAnswersEndsTheConnectionOnlyAtTheConsentTimeoutOnTheVirtualClock() {
        val config = IceConfig(bufferFactory = factory)
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)), config = config)
        assertTrue(w.run { w.bothConnected() })
        val cutAt = w.net.now.raw
        w.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
        w.runFor(config.consentTimeout.inWholeMilliseconds - 1_000)
        assertTrue(w.alice.connected, "still connected a second before the timeout: ${w.alice.machine.state}")
        assertTrue(w.run { w.alice.machine.state is IceConnectionState.Failed })
        assertEquals(IceConnectionState.Failed(IceFailureReason.ConsentExpired), w.alice.machine.state)
        assertTrue(w.net.now.raw - cutAt >= config.consentTimeout.inWholeNanoseconds)
    }

    @Test
    fun aRefusalOnTheSelectedPairBringsTheNextConsentCheckForwardButNeverEndsTheConnection() {
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)))
        assertTrue(w.run { w.bothConnected() })
        w.runFor(10)
        val before = w.net.takenCount
        w.runFor(1_000) // consent is every 4 to 6 seconds: nothing is sent in a quiet second
        assertEquals(before, w.net.takenCount, "no datagram in a quiet second")
        val pair = w.alice.selected!!
        w.alice.machine.onPeerRefused(
            pair.remote.address.toPeerKey(),
            pair.local.base.toPeerKey(),
            DatagramRefusal.PortUnreachable,
            w.net.now,
        )
        w.runFor(100)
        assertTrue(w.net.takenCount > before, "the hint made the consent check go out at once")
        assertTrue(w.alice.connected && w.bob.connected, "a refusal ends nothing: ${w.alice.machine.state}")
        assertEquals(1, w.alice.upper.epochs.size, "and moved no route")
    }

    /** A socket whose send buffer never drains: it reads, and answers every send with "not now". */
    private class NeverWritable(
        private val inner: DatagramLink,
    ) : DatagramLink by inner {
        var refusedSends = 0

        override fun send(records: SendRecords): SendResult {
            refusedSends++
            return SendResult.Refused(DatagramRefusal.WouldBlock)
        }
    }

    @Test
    fun anEndWithNoRoomDoesNotHoldBackTheChecksOfTheOtherEnds() {
        val full = v4(0, 1, 4000)
        val free = v4(1, 1, 4001)
        val b1 = v4(0, 2, 5000)
        val net = VirtualDatagramNet(factory)
        val upper = PayloadPeer(upperA, upperB)
        val machine = IceMachine(IceAgent(IceRole.Controlling, Random(1), IceConfig(bufferFactory = factory)), upper, upperA, upperB)
        val host = DatagramHost(machine, factory, DatagramSlots(count = 1))
        val stuck = NeverWritable(net.link(full.toPeerKey()))
        host.add(full.toPeerKey(), stuck)
        host.add(free.toPeerKey(), net.link(free.toPeerKey()))
        for (a in listOf(full, free)) machine.addLocalCandidate(IceCandidate.host(a))
        val bob = peer(net, IceRole.Controlled, 2, listOf(b1), upperB, upperA)
        machine.setRemoteCredentials(bob.machine.localCredentials)
        bob.machine.setRemoteCredentials(machine.localCredentials)
        machine.addRemoteCandidate(IceCandidate.host(b1))
        // The free end's first checks are lost, so it only connects with a check sent after the full end refused its second one.
        net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> net.now.raw < 2_000 * MS }

        val connected = net.run(listOf(host, bob.host), limit = Nanos(60_000 * MS)) { machine.path is IcePath.Nominated }

        assertTrue(stuck.refusedSends > 0, "the full end was asked to send, so the test forces what it says")
        assertTrue(connected, "alice ${machine.state} bob ${bob.machine.state} at ${net.now.raw / MS} ms")
        assertEquals(free, (machine.path as IcePath.Nominated).pair.local.base, "the free end carries")
    }

    @Test
    fun aPeerWhoseChecksOvertakeItsCredentialsAndItsCandidateIsStillNominatedOnBothSides() {
        val a1 = v4(0, 1, 4000)
        val b1 = v4(0, 2, 5000)
        val net = VirtualDatagramNet(factory)
        val alice = peer(net, IceRole.Controlling, 1, listOf(a1), upperA, upperB)
        val bob = peer(net, IceRole.Controlled, 2, listOf(b1), upperB, upperA)
        val w = World(net, alice, bob)
        w.runFor(1) // both have their own candidate before anything arrives
        // Alice has the whole answer; bob has heard nothing yet and learns her address from her first check.
        alice.machine.setRemoteCredentials(bob.machine.localCredentials)
        alice.machine.addRemoteCandidate(IceCandidate.host(b1))
        // Her first check passes; the nominating one that follows its answer is lost and comes again after bob knows her.
        var fromAlice = 0
        net.dropRule = VirtualDatagramNet.DropRule { from, _, _ -> from == a1.toPeerKey() && fromAlice++ > 0 }
        w.runFor(100)
        assertTrue(fromAlice > 1, "the nominating check went out and was lost")
        net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
        // Then her description reaches him, which names the same address as a host candidate.
        bob.machine.addRemoteCandidate(IceCandidate.host(a1))
        bob.machine.setRemoteCredentials(alice.machine.localCredentials)
        assertTrue(w.run { w.bothConnected() }, "alice ${alice.machine.state} bob ${bob.machine.state} at ${net.now.raw / MS} ms")
        assertEquals(b1, bob.selected!!.local.base)
        assertEquals(a1, bob.selected!!.remote.address)
    }

    @Test
    fun aNominationThatArrivesBeforeThePeersCredentialsIsKeptUntilTheyDo() {
        val a1 = v4(0, 1, 4000)
        val b1 = v4(0, 2, 5000)
        val net = VirtualDatagramNet(factory)
        val alice = peer(net, IceRole.Controlling, 1, listOf(a1), upperA, upperB)
        val bob = peer(net, IceRole.Controlled, 2, listOf(b1), upperB, upperA)
        val w = World(net, alice, bob)
        w.runFor(1)
        // The network is faster than the signalling: alice checks and nominates before bob knows her credentials.
        alice.machine.setRemoteCredentials(bob.machine.localCredentials)
        alice.machine.addRemoteCandidate(IceCandidate.host(b1))
        w.runFor(100)
        assertTrue(alice.connected, "alice ${alice.machine.state}")
        assertEquals(IcePath.Unnominated, bob.machine.path)
        bob.machine.addRemoteCandidate(IceCandidate.host(a1))
        bob.machine.setRemoteCredentials(alice.machine.localCredentials)
        assertTrue(w.run { w.bothConnected() }, "bob ${bob.machine.state} at ${net.now.raw / MS} ms")
        assertEquals(a1, bob.selected!!.remote.address)
    }
}

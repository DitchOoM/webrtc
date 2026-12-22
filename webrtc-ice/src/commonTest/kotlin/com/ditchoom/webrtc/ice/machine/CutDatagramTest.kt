@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.TurnMachine
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A datagram larger than the memory for it was dropped: each layer tells the one above under the names that one knows. */
class CutDatagramTest : IceWorlds() {
    private class Hearing(
        private val inner: PayloadPeer,
    ) : DatagramMachine by inner {
        val cuts = ArrayList<Pair<PeerKey, PeerKey>>()

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) {
            cuts += from to on
        }
    }

    @Test
    fun iceTellsOfThePeersAndOfNobodyElses() {
        val a1 = v4(0, 1, 4000)
        val b1 = v4(0, 2, 5000)
        val net = VirtualDatagramNet(factory)
        val upper = Hearing(PayloadPeer(upperA, upperB))
        val ice = IceMachine(IceAgent(IceRole.Controlling, Random(1), IceConfig(bufferFactory = factory)), upper, upperA, upperB)
        val host =
            com.ditchoom.io.datagram
                .DatagramHost(ice, factory)
        host.add(a1.toPeerKey(), net.link(a1.toPeerKey()))
        ice.addLocalCandidate(IceCandidate.host(a1))
        val bob = peer(net, IceRole.Controlled, 2, listOf(b1), upperB, upperA)
        ice.setRemoteCredentials(bob.machine.localCredentials)
        bob.machine.setRemoteCredentials(ice.localCredentials)
        ice.addRemoteCandidate(IceCandidate.host(b1))
        bob.machine.addRemoteCandidate(IceCandidate.host(a1))
        assertTrue(net.run(listOf(host, bob.host), limit = Nanos(1_000 * MS)) { ice.path is IcePath.Nominated })
        ice.onCut(v4(9, 9, 9).toPeerKey(), a1.toPeerKey(), net.now)
        ice.onCut(b1.toPeerKey(), a1.toPeerKey(), net.now)
        assertEquals(listOf(upperB to upperA), upper.cuts.toList())
        host.close(net.now)
        bob.host.close(net.now)
    }

    @Test
    fun aRelayPassesOnWhatCameToAnotherEnd() {
        val upper = Hearing(PayloadPeer(upperA, upperB))
        val local = v4(0, 1, 4000).toPeerKey()
        val turn = TurnMachine(upper, local, v4(0, 90, 3478).toPeerKey(), "alice", "secret", factory)
        val other = v4(1, 1, 4001).toPeerKey()
        turn.onCut(v4(0, 90, 3478).toPeerKey(), local, Nanos(0)) // no relayed address yet, so nobody above has an end it could be for
        turn.onCut(upperB, other, Nanos(0))
        assertEquals(listOf(upperB to other), upper.cuts.toList())
        turn.free()
    }
}

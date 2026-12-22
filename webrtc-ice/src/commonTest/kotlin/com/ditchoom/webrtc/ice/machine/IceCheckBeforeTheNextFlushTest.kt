@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A candidate of ours is signalled as soon as its end is open, and a loop reads what has arrived before it flushes. So the peer's first check can
 * be there in the same turn as the command that tells the agent of that end.
 */
class IceCheckBeforeTheNextFlushTest : IceWorlds() {
    @Test
    fun theFirstCheckIsAnsweredAlsoWhenItComesWithTheCommand() {
        val here = v4(0, 1, 4000)
        val there = v4(0, 2, 5000)
        val net = VirtualDatagramNet(factory, latencyNanos = 1 * MS)
        val bob = peer(net, IceRole.Controlled, 2, listOf(there), upperB, upperA)
        val ice =
            IceMachine(
                IceAgent(IceRole.Controlling, Random(1), IceConfig(bufferFactory = factory)),
                PayloadPeer(upperA, upperB),
                upperA,
                upperB,
            )
        val host = DatagramHost(ice, factory)
        host.add(here.toPeerKey(), net.link(here.toPeerKey()))
        host.turn(net.now)
        bob.machine.setRemoteCredentials(ice.localCredentials)
        bob.machine.addRemoteCandidate(IceCandidate.host(here))
        bob.host.turn(net.now) // its check is on the way

        net.advanceTo(Nanos(1 * MS))
        ice.addLocalCandidate(IceCandidate.host(here))
        ice.setRemoteCredentials(bob.machine.localCredentials)
        ice.addRemoteCandidate(IceCandidate.host(there))
        val hosts = listOf(host, bob.host)
        net.run(hosts, limit = Nanos(60_000 * MS)) { ice.path is IcePath.Nominated && bob.machine.path is IcePath.Nominated }
        assertIs<IcePath.Nominated>(bob.machine.path)
        assertEquals(5, net.now.raw / MS, "a check, its answer with our own check, the answer with the nomination, and its answer")
        host.close(net.now)
        bob.host.close(net.now)
    }
}

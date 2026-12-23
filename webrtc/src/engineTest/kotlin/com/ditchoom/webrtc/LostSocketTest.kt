@file:OptIn(InternalLinkLoopApi::class)

package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.wrapping
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.truncated
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A socket of a session that dies takes its own pairs with it and nothing else, and a datagram too large to be received takes nothing at all. */
class LostSocketTest {
    /** Two addresses for alice, on new ports in every generation; [ends] are all of them, the better one of each generation first. */
    private class TwoAddresses : IceGatheringPolicy {
        val ends = ArrayList<List<TransportAddress>>()

        override suspend fun plan(): GatherPlan {
            val port = 4000 + ends.size
            val both = listOf(addressOf(ALICE, port), addressOf("10.0.1.1", port))
            ends += both
            return GatherPlan(both)
        }
    }

    private fun TestScope.statesOf(pc: PeerConnection): List<PeerConnectionState> =
        ArrayList<PeerConnectionState>().also { seen -> backgroundScope.launch { pc.connectionState.collect { seen += it } } }

    private fun List<PeerConnectionState>.neverLost(what: String) =
        assertTrue(none { it is PeerConnectionState.Lost || it is PeerConnectionState.Failed }, "$what: $this")

    /** Before the first check over the better pair has been answered, whichever part of the way it has gone. */
    @Test
    fun inTheHandshakeTheOtherPairCarriesOn() {
        for (after in listOf(0, 10, 30, 45)) {
            sessionTest {
                val plans = TwoAddresses()
                val p = TwoPeers(backgroundScope, testNet(latency = 25.milliseconds), plans)
                val states = listOf(statesOf(p.alice), statesOf(p.bob))
                val chat = p.alice.createDataChannel(DataChannelConfig(label = "chat"))
                p.negotiate()
                delay(after.milliseconds)
                val dead = plans.ends.single().first()
                p.net.takeDown(dead)
                TwoPeers.connected(p.alice)
                TwoPeers.connected(p.bob)
                assertEquals("over the other", TwoPeers.echo(chat, "over the other"), "after $after ms")
                assertTrue(dead !in p.net.openEnds)
                for (s in states) s.neverLost("after $after ms")
            }
        }
    }

    /** The pair in use goes on carrying data, and the restart ends on the socket that is left. */
    @Test
    fun inARestartOneOfTheNewSocketsIsEnough() {
        for (after in listOf(0, 10, 30, 45)) {
            sessionTest {
                val plans = TwoAddresses()
                val p = TwoPeers(backgroundScope, testNet(latency = 25.milliseconds), plans)
                val states = listOf(statesOf(p.alice), statesOf(p.bob))
                val chat = p.connect()
                p.alice.restartIce()
                p.negotiate()
                delay(after.milliseconds)
                val (dead, left) = plans.ends.last()
                p.net.takeDown(dead)
                assertEquals("meanwhile", TwoPeers.echo(chat, "meanwhile"))
                p.alice.connectionState.first {
                    it is PeerConnectionState.Connected && (it.path as? SelectedPath.Known)?.pair?.local?.base == left
                }
                assertEquals("after", TwoPeers.echo(chat, "after"), "after $after ms")
                for (s in states) s.neverLost("after $after ms")
            }
        }
    }

    /** Every read of every socket hears of datagrams that did not fit: from a stranger, and from where the peer is. */
    private class Flooded(
        private val under: VirtualIceNetwork,
    ) : IceNetwork by under {
        var cuts = 0
            private set
        private val stranger = addressOf("10.0.9.9", 666).toPeerKey()

        override fun enter(): LoopNetwork =
            under.enter().wrapping { loop ->
                object : ParkedLoop by loop {
                    override fun open(
                        at: TransportAddress,
                        fragmentation: EndFragmentation,
                    ): EndOpened =
                        when (val opened = loop.open(at, fragmentation)) {
                            is EndOpened.Opened -> EndOpened.Opened(opened.local, End(opened.link))
                            is EndOpened.Refused -> opened
                        }
                }
            }

        private inner class End(
            private val link: DatagramLink,
        ) : DatagramLink by link {
            override fun receive(into: ReceiveRecords): ReceiveResult {
                val from = listOf(stranger) + under.openEnds.map { it.toPeerKey() }
                for (peer: PeerKey in from) into.truncated(peer)
                cuts += from.size
                return link.receive(into)
            }
        }
    }

    @Test
    fun datagramsThatAreTooLargeEndNothing() =
        sessionTest {
            val net = testNet(latency = 25.milliseconds)
            val flooded = Flooded(net)
            val alice = session(backgroundScope, flooded, GenerationalGathering(ALICE, 4000))
            val bob = session(backgroundScope, flooded, GenerationalGathering(BOB, 5000))
            val p = TwoPeers(backgroundScope, net, alice, bob)
            val states = listOf(statesOf(alice), statesOf(bob))
            val chat = p.connect()
            repeat(100) { assertEquals("$it", TwoPeers.echo(chat, "$it")) }
            val before = alice.connectionState.value
            alice.restartIce()
            p.negotiate()
            alice.connectionState.first { it is PeerConnectionState.Connected && it != before }
            assertEquals("after", TwoPeers.echo(chat, "after"))
            delay(60.seconds)
            assertEquals("later", TwoPeers.echo(chat, "later"))
            assertTrue(flooded.cuts > 1_000, "${flooded.cuts}")
            for (s in states) s.neverLost("flooded")
        }
}

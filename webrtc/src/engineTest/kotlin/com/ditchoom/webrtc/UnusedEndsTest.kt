package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.SecondRoute
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Without a second route a session has a socket for each address of its host until it has settled on a way, and then the one it uses (RFC 8445 section 8.3). */
class UnusedEndsTest {
    /** [hosts] addresses, each in a network of its own, with new ports in every generation. */
    private fun plans(
        last: Int,
        hosts: Int,
    ): IceGatheringPolicy {
        var port = 4000 + 100 * last
        return IceGatheringPolicy {
            port++
            GatherPlan(List(hosts) { addressOf("10.0.$it.$last", port) })
        }
    }

    private fun VirtualIceNetwork.endsOf(last: Int): Set<TransportAddress> = openEnds.filter { it.ip.toString().endsWith(".$last") }.toSet()

    private fun PeerConnection.localEnd(): TransportAddress =
        assertIs<SelectedPath.Known>(assertIs<PeerConnectionState.Connected>(connectionState.value).path).pair.local.base

    private fun TestScope.peers(net: VirtualIceNetwork = testNet()) =
        TwoPeers(backgroundScope, net, alone(net, plans(1, 6)), alone(net, plans(2, 6)))

    private fun TestScope.alone(
        net: VirtualIceNetwork,
        plans: IceGatheringPolicy,
    ) = session(backgroundScope, net, plans, config = PeerConnectionConfig.Default.withSecondRoute(SecondRoute.None))

    @Test
    fun oneEndIsLeftOnEachSideAndTheSessionGoesOn() =
        sessionTest {
            val p = peers()
            val chat = p.connect()
            assertEquals(12, p.net.openEnds.size)
            testScheduler.advanceTimeBy(15.seconds)
            assertEquals(setOf(p.alice.localEnd()), p.net.endsOf(1))
            assertEquals(setOf(p.bob.localEnd()), p.net.endsOf(2))
            val pair = p.alice.connectionState.value
            repeat(10) {
                delay(1.minutes)
                assertEquals("still here", TwoPeers.echo(chat, "still here"))
            }
            assertEquals(pair, p.alice.connectionState.value)
        }

    @Test
    fun nothingIsFreedBeforeThePairHasProvedItself() =
        sessionTest {
            val p = peers()
            p.connect()
            testScheduler.advanceTimeBy(3.seconds)
            assertEquals(12, p.net.openEnds.size)
        }

    /** A peer that has not freed its own ends goes on checking. It gets no answer on those we have closed, and nobody is disturbed. */
    @Test
    fun aPeerThatStillUsesAFreedEndHearsNothingAndTheSessionGoesOn() =
        sessionTest {
            val net = testNet()
            val p = peers(net)
            val chat = p.connect()
            val before = net.endsOf(1)
            testScheduler.advanceTimeBy(15.seconds)
            val state = p.alice.connectionState.value
            val freed = (before - net.endsOf(1)).toList()
            assertEquals(5, freed.size)
            val late = net.net.link(addressOf("10.0.0.99", 9).toPeerKey())
            val outbox = DatagramOutbox(late, BufferFactory.Default, 8, 100)
            val nominating = bufferOf(20)
            for (end in freed) outbox.put(end.toPeerKey(), late.local, nominating)
            late.send(outbox)
            testScheduler.advanceTimeBy(2.minutes)
            assertEquals(1, net.endsOf(1).size)
            assertEquals(state, p.alice.connectionState.value)
            assertEquals("fine", TwoPeers.echo(chat, "fine"))
        }

    private fun bufferOf(size: Int) =
        BufferFactory.Default.allocate(size.bytes).also { b ->
            repeat(size) { b.writeByte(0) }
            b.resetForRead()
        }

    @Test
    fun aRestartGathersOnEveryAddressAgainAndFreesAgain() =
        sessionTest {
            val p = peers()
            val chat = p.connect()
            testScheduler.advanceTimeBy(15.seconds)
            assertEquals(2, p.net.openEnds.size)
            val first = p.alice.localEnd()
            p.alice.restartIce()
            p.negotiate()
            testScheduler.runCurrent()
            assertTrue(p.net.endsOf(1).size >= 6, "gathered anew: ${p.net.endsOf(1)}")
            p.alice.connectionState.first { it is PeerConnectionState.Connected && p.alice.localEnd() != first }
            assertEquals("after", TwoPeers.echo(chat, "after"))
            testScheduler.advanceTimeBy(20.seconds)
            assertEquals(2, p.net.openEnds.size)
        }

    /**
     * The best pair is silent for a while around its nomination, at every place and for every length, so a second one is nominated beside it. Both
     * sides are on one pair in the end, whichever that is, and none has closed what the other still uses.
     */
    @Test
    fun aNominationThatComesLateFindsItsEndOpen() =
        sessionTest {
            for (from in 0..6) {
                for (length in listOf(1, 3, 6, 12, 40)) {
                    val net = testNet()
                    val p = TwoPeers(backgroundScope, net, plans(1, 2), plans(2, 2))
                    var seen = 0
                    val best = setOf(addressOf("10.0.0.1", 4101).toPeerKey(), addressOf("10.0.0.2", 4201).toPeerKey())
                    net.net.dropRule =
                        VirtualDatagramNet.DropRule { a, b, _ -> a in best && b in best && seen++ in from until from + length }
                    val chat = p.connect()
                    testScheduler.advanceTimeBy(90.seconds)
                    val what = "silent from $from for $length"
                    val ours =
                        assertIs<SelectedPath.Known>(
                            assertIs<PeerConnectionState.Connected>(p.alice.connectionState.value, what).path,
                        ).pair
                    val theirs =
                        assertIs<SelectedPath.Known>(
                            assertIs<PeerConnectionState.Connected>(p.bob.connectionState.value, what).path,
                        ).pair
                    assertEquals(ours.local.base, theirs.remote.address, what)
                    assertEquals(theirs.local.base, ours.remote.address, what)
                    assertEquals("fine", TwoPeers.echo(chat, "fine"), what)
                    p.alice.close()
                    p.bob.close()
                }
            }
        }
}

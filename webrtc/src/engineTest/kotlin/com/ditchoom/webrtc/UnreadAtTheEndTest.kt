package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** What had arrived when the peer ended the connection is the application's to read, until it closes the connection itself. */
class UnreadAtTheEndTest {
    private fun TestScope.on(
        net: VirtualIceNetwork,
        ip: String,
    ) = webRtcIn(net, backgroundScope, { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ip, 0))) } }).peerConnection()

    private class Two(
        val alice: PeerConnection,
        val bob: PeerConnection,
        val ours: DataChannel,
        val net: VirtualIceNetwork,
    )

    /** Alice has sent three messages, and Bob has read none. */
    private suspend fun TestScope.connected(): Two {
        val net = testNet()
        val alice = on(net, ALICE).orFail()
        val bob = on(net, BOB).orFail()
        backgroundScope.launch { for (c in alice.localIceCandidates) bob.addIceCandidate(c).orFail() }
        backgroundScope.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c).orFail() }
        val ours = alice.createDataChannel("file").orFail()
        bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
        alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()
        for (i in 1..SENT) ours.send("$i").orFail()
        testScheduler.runCurrent()
        return Two(alice, bob, ours, net)
    }

    @Test
    fun aReaderThatIsLateStillGetsWhatHadArrived() =
        sessionTest {
            val two = connected()
            two.ours.close()
            val theirs = two.bob.incomingDataChannels.receive()
            two.alice.close()
            two.bob.connectionState.first { it is PeerConnectionState.Closed }
            testScheduler.runCurrent()
            val got = ArrayList<String>()
            val end = theirs.receiveEach { got += (it as ReceivedMessage.Text).text }
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), end)
            assertEquals(listOf("1", "2", "3"), got)
            two.bob.close()
            assertEquals<ChannelEnd>(
                ChannelEnd.Closed(Side.Peer),
                theirs.receiveEach { fail("handed over") },
                "it was all, before and after",
            )
        }

    /** The application is leaving: nothing is handed to it any more, and it is not told that this was all. */
    @Test
    fun afterOurOwnCloseNothingIsHandedOver() =
        sessionTest {
            val two = connected()
            val theirs = two.bob.incomingDataChannels.receive()
            two.bob.close()
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), theirs.receiveEach { fail("handed over") })
        }

    private enum class Step { ChannelHere, ConnectionHere, Peer }

    private enum class PeersEnd(
        val isIt: (ChannelEnd) -> Boolean,
        val comeAbout: suspend TestScope.(Two) -> Unit,
    ) {
        Channel({ it == ChannelEnd.Closed(Side.Peer) }, { it.ours.close() }),
        Connection({ it == ChannelEnd.ConnectionEnded(Side.Peer) }, { it.alice.close() }),
        Failure(
            { it is ChannelEnd.Failed },
            { it.net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true } },
        ),
    }

    private suspend fun DataChannel.readAll() = repeat(SENT) { assertEquals("${it + 1}", nextText()) }

    /**
     * Every order of our two closes and the peer's end, with all read before them or nothing. The first end of the reading stands: a reader of each
     * moment after it hears the same.
     */
    private fun everyOrder(peers: PeersEnd) =
        sessionTest {
            for (read in listOf(true, false)) {
                for (order in ORDERS) {
                    val two = connected()
                    val theirs = two.bob.incomingDataChannels.receive()
                    if (read) theirs.readAll()
                    val told = ArrayList<Deferred<ChannelEnd>>()
                    for (step in order) {
                        when (step) {
                            Step.ChannelHere -> theirs.close()
                            Step.ConnectionHere -> two.bob.close()
                            Step.Peer -> {
                                peers.comeAbout(this, two)
                                theirs.awaitClosed()
                            }
                        }
                        // Before the first end of the reading a reader would take what this is about.
                        val over = step != Step.Peer || read || told.isNotEmpty()
                        if (over) told += async { theirs.receiveEach { fail("handed over") } }
                        testScheduler.runCurrent()
                    }
                    val expected =
                        when (order.first { !(it == Step.Peer && !read) }) {
                            Step.Peer -> theirs.awaitClosed().also { assertTrue(peers.isIt(it), "$it") }
                            Step.ChannelHere -> ChannelEnd.Closed(Side.Here)
                            Step.ConnectionHere -> ChannelEnd.ConnectionEnded(Side.Here)
                        }
                    val what = "$order with ${if (read) "all" else "nothing"} read"
                    for (end in told) assertEquals(expected, end.await(), what)
                    assertEquals(expected, theirs.receiveEach { fail("handed over") }, what)
                    two.alice.close()
                }
            }
        }

    @Test
    fun withAChannelThatThePeerCloses() = everyOrder(PeersEnd.Channel)

    @Test
    fun withAConnectionThatThePeerCloses() = everyOrder(PeersEnd.Connection)

    @Test
    fun withAConnectionThatFails() = everyOrder(PeersEnd.Failure)

    /** Some of it was handed over, and the rest was not. */
    @Test
    fun oneThatWasReadIsNotAll() =
        sessionTest {
            val two = connected()
            two.alice.close()
            val theirs = two.bob.incomingDataChannels.receive()
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Peer), theirs.awaitClosed())
            assertEquals("1", theirs.nextText())
            two.bob.close()
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), theirs.receiveEach { fail("handed over") })
        }

    private companion object {
        const val SENT = 3
        val ORDERS =
            Step.entries.flatMap { a -> (Step.entries - a).flatMap { b -> (Step.entries - a - b).map { c -> listOf(a, b, c) } } }
    }
}

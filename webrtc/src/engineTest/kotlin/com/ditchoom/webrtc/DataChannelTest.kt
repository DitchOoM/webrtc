package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.ChannelIdentity
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelOpenRefusal
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedReason
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** One data channel from its making to its end, whoever ends it and however. */
class DataChannelTest {
    private class Pair(
        val alice: NativePeerConnection,
        val bob: NativePeerConnection,
        val net: com.ditchoom.datagramsim.VirtualIceNetwork,
    ) {
        suspend fun negotiate() {
            bob.setRemoteDescription(alice.setLocalDescription())
            alice.setRemoteDescription(bob.setLocalDescription())
        }
    }

    private fun TestScope.pair(): Pair {
        val net = testNet()
        val alice = NativePeerConnection(backgroundScope, net, GenerationalGathering(ALICE, 4000))
        val bob = NativePeerConnection(backgroundScope, net, GenerationalGathering(BOB, 5000))
        for ((from, to) in listOf(alice to bob, bob to alice)) {
            backgroundScope.launch { for (c in from.localIceCandidates) runCatching { to.addIceCandidate(c) } }
        }
        return Pair(alice, bob, net)
    }

    /** What a collector got, and how it ended: null when it completed. */
    private class Received(
        val texts: List<String>,
        val end: WebRtcErrorKind?,
    )

    private suspend fun DataChannel.receiveAll(): Received {
        val texts = ArrayList<String>()
        return try {
            receive().collect { texts += it.contentAsString() }
            Received(texts, null)
        } catch (e: WebRtcException) {
            Received(texts, e.kind)
        }
    }

    @Test
    fun itIsTheSameObjectBeforeTheConnectionAndAfterAndAtBothEnds() =
        runTest {
            val p = pair()
            val config = DataChannelConfig(label = "chat", protocol = "v1")
            val early = p.alice.createDataChannel(config)
            assertEquals(DataChannelState.Connecting, early.state.value)
            assertSame(config, early.config)
            val sent = async { early.send("early") }
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            assertEquals("chat" to "v1", theirs.config.label to theirs.config.protocol)
            assertEquals("early", theirs.receive().first().contentAsString())
            sent.await()
            assertEquals(early.state.value, theirs.state.value)
            assertIs<DataChannelState.Open>(early.state.value)

            val late = p.alice.createDataChannel(DataChannelConfig(label = "late"))
            late.send("late")
            assertEquals(
                "late",
                p.bob.incomingDataChannels
                    .receive()
                    .receive()
                    .first()
                    .contentAsString(),
            )
            late.awaitBufferedAmountLow()
            assertEquals(0, late.bufferedAmount.value.bytes)
        }

    @Test
    fun theChannelClosedByThePeerCompletesWithEverything() =
        runTest {
            val p = pair()
            val ours = p.alice.createDataChannel()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            for (i in 1..20) ours.send("$i")
            ours.close()
            val received = theirs.receiveAll()
            assertEquals((1..20).map { "$it" }, received.texts)
            assertEquals(null, received.end)
            assertEquals(DataChannelState.Closed(DataChannelEnd.ClosedByPeer), theirs.state.value)
            assertEquals(DataChannelState.Closed(DataChannelEnd.ClosedHere), ours.state.value)
            assertEquals(WebRtcErrorKind.Peer.ClosedIt, kindOf { theirs.send("late") })
            assertEquals(WebRtcErrorKind.ClosedHere, kindOf { ours.send("late") })
            assertEquals(null, ours.receiveAll().end)
            assertIs<PeerConnectionState.Connected>(p.bob.connectionState.value)
        }

    /** Everything arrives, and still nobody said that this was all: a file that stops here must not look complete. */
    @Test
    fun aConnectionClosedUnderAnOpenChannelIsNoOrderlyEndForIt() =
        runTest {
            val p = pair()
            val ours = p.alice.createDataChannel()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            val here = async { ours.receiveAll() }
            for (i in 1..20) ours.send("$i")
            p.alice.close()
            val received = theirs.receiveAll()
            assertEquals((1..20).map { "$it" }, received.texts)
            assertEquals(WebRtcErrorKind.Peer.ClosedIt, received.end)
            assertEquals(DataChannelState.Closed(DataChannelEnd.ConnectionOver(ConnectionEnd.ClosedByPeer)), theirs.state.value)
            assertEquals(WebRtcErrorKind.ClosedHere, here.await().end)
            assertEquals(DataChannelState.Closed(DataChannelEnd.ConnectionOver(ConnectionEnd.ClosedHere)), ours.state.value)
        }

    /** The peer's close ends this side as its own would: every call says so, nothing is held, and nothing changes it afterwards. */
    @Test
    fun thePeersCloseIsTheEndHereToo() =
        runTest {
            val p = pair()
            p.alice.createDataChannel()
            p.negotiate()
            TwoPeers.connected(p.bob)
            p.alice.close()
            assertEquals(PeerConnectionState.Closed.ByPeer, p.bob.connectionState.first { it is PeerConnectionState.Closed })
            assertEquals(Negotiation.Closed, p.bob.negotiation.value)
            assertEquals(NegotiationNeed.NotNeeded, p.bob.negotiationNeeded.value)
            val calls =
                listOf<suspend () -> Any?>(
                    { p.bob.createOffer() },
                    { p.bob.createAnswer() },
                    { p.bob.setLocalDescription() },
                    { p.bob.createDataChannel() },
                    { p.bob.rollback() },
                )
            for (call in calls) assertEquals(WebRtcErrorKind.Peer.ClosedIt, kindOf { call() })
            delay(10_000)
            assertTrue(
                p.bob.incomingDataChannels
                    .receiveCatching()
                    .isSuccess,
                "the channel the peer had opened",
            )
            assertTrue(
                p.bob.incomingDataChannels
                    .receiveCatching()
                    .isClosed,
            )
            assertEquals(emptySet(), p.net.openEnds, "both have given everything back, and bob's application has done nothing")
            p.bob.close()
            assertEquals(PeerConnectionState.Closed.ByPeer, p.bob.connectionState.value, "the first end stands")
        }

    /** Only the application can bring the connection back, so whoever sends is told, before the first connection and after. */
    @Test
    fun aSendOnAConnectionThatFailedThrowsAndWorksAgainAfterARestart() =
        runTest {
            val p = pair()
            val ours = p.alice.createDataChannel()
            val lost = VirtualDatagramNet.DropRule { _, _, _ -> true }
            p.net.net.dropRule = lost
            val early = async { kindOf { ours.send("early") } }
            val received = ArrayList<String>()
            backgroundScope.launch { for (c in p.bob.incomingDataChannels) c.receive().collect { received += it.contentAsString() } }
            p.negotiate()
            val failure = TwoPeers.failed(p.alice)
            assertIs<IceFailureReason>(assertIs<PeerConnectionFailureReason.Ice>(failure).reason)
            assertEquals(WebRtcErrorKind.Network(failure), early.await())
            assertEquals(WebRtcErrorKind.Network(failure), kindOf { ours.send("early") })
            assertEquals(DataChannelState.Connecting, ours.state.value, "the channel is not over")

            suspend fun mend() {
                p.net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
                p.alice.restartIce()
                p.negotiate()
                TwoPeers.connected(p.alice)
            }
            mend()
            ours.send("first")
            p.net.net.dropRule = lost
            val waiting = List(40) { async { runCatching { ours.send("m".repeat(60_000)) } } }
            val again = WebRtcErrorKind.Network(TwoPeers.failed(p.alice))
            val outcomes = waiting.map { it.await() }
            val notSent = outcomes.mapNotNull { it.exceptionOrNull() }.map { (it as WebRtcException).kind }
            assertTrue(notSent.isNotEmpty(), "there was no room for all")
            assertEquals(List(notSent.size) { again }, notSent)
            assertEquals(again, kindOf { ours.send("while it is down") })
            mend()
            ours.send("last")
            testScheduler.advanceTimeBy(60_000)
            assertEquals("first", received.first())
            assertEquals("last", received.last())
            assertEquals(outcomes.count { it.isSuccess } + 2, received.size, "what was taken arrives, and nothing else")
        }

    @Test
    fun aChannelThatCannotBeOpenedSaysSoTheSameWayEarlyAndLate() =
        runTest {
            val p = pair()
            val taken = DataChannelConfig(label = "mine", identity = ChannelIdentity.Negotiated(StreamId(7)))
            p.alice.createDataChannel(taken)
            val early = p.alice.createDataChannel(taken)
            p.negotiate()
            TwoPeers.connected(p.alice)
            val late = p.alice.createDataChannel(taken)
            val refused = DataChannelOpenRefusal.StreamIdInUse(StreamId(7))
            for (channel in listOf(early, late)) {
                assertEquals(
                    DataChannelEnd.Refused(refused),
                    (channel.state.first { it is DataChannelState.Closed } as DataChannelState.Closed).end,
                )
                assertEquals<WebRtcErrorKind>(WebRtcErrorKind.UsedWrongly.ChannelRefused(refused), kindOf { channel.send("x") })
                assertEquals<WebRtcErrorKind?>(WebRtcErrorKind.UsedWrongly.ChannelRefused(refused), channel.receiveAll().end)
            }
        }

    @Test
    fun aMessageThePeerDoesNotTakeIsRefusedAndTheChannelGoesOn() =
        runTest {
            val p = pair()
            val ours = p.alice.createDataChannel()
            p.negotiate()
            val limit = (p.alice.peerMessageLimit.value as com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit.Advertised).bytes
            val kind = kindOf { ours.send("m".repeat(limit.toInt() + 1)) }
            val reason = assertIs<WebRtcErrorKind.UsedWrongly.MessageTooLarge>(kind).reason
            assertEquals<MessageRefusedReason>(MessageRefusedReason.ExceedsAdvertisedLimit(limit + 1, limit), reason)
            ours.send("small")
            assertEquals(
                "small",
                p.bob.incomingDataChannels
                    .receive()
                    .receive()
                    .take(1)
                    .toList()
                    .single()
                    .contentAsString(),
            )
        }

    /** Closed before it was open: it never opens at the peer, and the connection does without it. */
    @Test
    fun oneThatIsClosedBeforeItIsOpenIsOverAtOnce() =
        runTest {
            val p = pair()
            val given = p.alice.createDataChannel(DataChannelConfig(label = "given up"))
            val waiting = async { given.receiveAll() }
            given.close()
            assertEquals(DataChannelState.Closed(DataChannelEnd.ClosedHere), given.state.value)
            assertEquals(null, waiting.await().end)
            assertEquals(WebRtcErrorKind.ClosedHere, kindOf { given.send("x") })
            p.negotiate()
            TwoPeers.connected(p.alice)
        }
}

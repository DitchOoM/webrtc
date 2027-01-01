package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.Lent
import com.ditchoom.io.LentAfterScope
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.ChannelIdentity
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelOpenRefusal
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedReason
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
            bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
            alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()
        }
    }

    private fun TestScope.pair(): Pair {
        val net = testNet()
        val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000))
        val bob = session(backgroundScope, net, GenerationalGathering(BOB, 5000))
        for ((from, to) in listOf(alice to bob, bob to alice)) {
            backgroundScope.launch { for (c in from.localIceCandidates) to.addIceCandidate(c).getOrElse { } }
        }
        return Pair(alice, bob, net)
    }

    private class Received(
        val texts: List<String>,
        val end: ChannelEnd,
    )

    private suspend fun DataChannel.receiveAll(): Received {
        val texts = ArrayList<String>()
        return Received(texts, receiveEach { texts += it.contentAsString() })
    }

    @Test
    fun itIsTheSameObjectBeforeTheConnectionAndAfterAndAtBothEnds() =
        sessionTest {
            val p = pair()
            val config = DataChannelConfig(label = "chat", protocol = "v1")
            val early = p.alice.createDataChannel(config).orFail()
            assertEquals(DataChannelState.Connecting, early.state.value)
            assertSame(config, early.config)
            val sent = async { early.send("early") }
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            assertEquals("chat" to "v1", theirs.config.label to theirs.config.protocol)
            assertEquals("early", theirs.nextText())
            sent.await()
            assertEquals(early.state.value, theirs.state.value)
            assertIs<DataChannelState.Open>(early.state.value)

            val late = p.alice.createDataChannel(DataChannelConfig(label = "late")).orFail()
            late.send("late").orFail()
            assertEquals(
                "late",
                p.bob.incomingDataChannels
                    .receive()
                    .nextText(),
            )
            late.awaitBufferedAmountLow().orFail()
            assertEquals(0, late.bufferedAmount.value.bytes)
        }

    @Test
    fun theChannelClosedByThePeerCompletesWithEverything() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            for (i in 1..20) ours.send("$i").orFail()
            ours.close()
            val received = theirs.receiveAll()
            assertEquals((1..20).map { "$it" }, received.texts)
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), received.end)
            assertEquals(DataChannelState.Closed(ChannelEnd.Closed(Side.Peer)), theirs.state.value)
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Here), ours.awaitClosed())
            assertEquals<Failure>(ChannelOver(ChannelEnd.Closed(Side.Peer)), failureOf { theirs.send("late") })
            assertEquals<Failure>(ChannelOver(ChannelEnd.Closed(Side.Here)), failureOf { ours.send("late") })
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Here), ours.receiveAll().end)
            assertIs<PeerConnectionState.Connected>(p.bob.connectionState.value)
        }

    /** The one truthful "all of it arrived" a sender gets, and what it sees until then. */
    @Test
    fun aClosedChannelSaysSoOnlyWhenThePeerHasEverything() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            val got = ArrayList<String>()
            val receiving = async { theirs.receiveEach { got += it.contentAsString() } }
            ours.awaitBufferedAmountLow().orFail()
            var heldUp = true
            p.net.net.dropRule = VirtualDatagramNet.DropRule { from, _, _ -> heldUp && from.port == 4000 }
            for (i in 1..30) ours.send("$i ${"x".repeat(2_000)}").orFail()
            ours.close()
            testScheduler.runCurrent()
            assertEquals<DataChannelState>(DataChannelState.Closing, ours.state.value)
            assertTrue(ours.bufferedAmount.value.bytes > 0, "it still tells what has not left")
            assertEquals<Failure>(ChannelOver(ChannelEnd.Closed(Side.Here)), failureOf { ours.send("late") })
            delay(3_000)
            assertEquals<DataChannelState>(DataChannelState.Closing, ours.state.value)
            assertTrue(got.isEmpty())
            heldUp = false
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Here), ours.awaitClosed())
            testScheduler.runCurrent()
            assertEquals(30, got.size, "it said so, and it was true")
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), receiving.await())
            assertEquals(0, ours.bufferedAmount.value.bytes)
        }

    @Test
    fun aConnectionThatIsLostWhileAChannelClosesIsNoReceipt() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            p.bob.incomingDataChannels.receive()
            p.net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
            ours.send("into nothing").orFail()
            ours.close()
            assertIs<ChannelEnd.Failed>(ours.awaitClosed())
        }

    @Test
    fun aConnectionClosedRightAfterItsChannelStillGivesTheReceipt() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            for (i in 1..20) ours.send("$i").orFail()
            ours.close()
            p.alice.close()
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Here), ours.awaitClosed())
            assertEquals(20, theirs.receiveAll().texts.size)
        }

    /** What had arrived is not handed out after a close, whichever of the two was closed and from where. */
    @Test
    fun noBlockBeginsAfterAClose() =
        sessionTest {
            for (closes in listOf<suspend (DataChannel, NativePeerConnection) -> Unit>({ c, _ -> c.close() }, { _, pc -> pc.close() })) {
                val p = pair()
                val ours = p.alice.createDataChannel().orFail()
                p.negotiate()
                val theirs = p.bob.incomingDataChannels.receive()
                for (i in 1..5) ours.send("$i").orFail()
                ours.awaitBufferedAmountLow().orFail()
                delay(1_000)
                var blocks = 0
                val end =
                    theirs.receiveEach {
                        blocks++
                        closes(theirs, p.bob)
                    }
                assertEquals(1, blocks)
                assertTrue(end == ChannelEnd.Closed(Side.Here) || end == ChannelEnd.ConnectionEnded(Side.Here), "$end")
                p.alice.close()
                p.bob.close()
            }
        }

    /** The buffer goes back when the block ends, and what is kept of it by mistake never reads what is in it then. */
    @Test
    fun bytesThatWereLentAreRefusedAfterTheirBlockAndACopyIsNot() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            ours.send(bufferOf("first")).orFail()
            ours.send(bufferOf("second")).orFail()
            val kept = ArrayList<Lent>()
            lateinit var copied: ReadBuffer
            theirs.receiveOne {
                kept += (it as ReceivedMessage.Binary).bytes
                assertEquals('f'.code.toByte(), kept.single().readByte())
                copied = it.copy()
            }
            assertFailsWith<LentAfterScope> { kept.single().readByte() }
            theirs.receiveOne { assertFailsWith<LentAfterScope> { kept.single()[0] } }
            assertEquals("irst", copied.readText(copied.remaining()), "what was left to read")
            copied.freeIfNeeded()
        }

    @Test
    fun oneMessageIsReadAndTheNextStaysAndTheEndIsAnAnswer() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            for (i in 1..3) ours.send("$i").orFail()
            ours.close()
            assertEquals(ReceivedOne.Message("1"), theirs.receiveOne { it.contentAsString() })
            assertFailsWith<IllegalStateException> { theirs.receiveOne { error("the block's own") } }
            assertEquals(ReceivedOne.Message("3"), theirs.receiveOne { it.contentAsString() })
            assertEquals<ReceivedOne<String>>(ReceivedOne.Ended(ChannelEnd.Closed(Side.Peer)), theirs.receiveOne { it.contentAsString() })
        }

    /** Everything arrives, and still nobody said that this was all: a file that stops here must not look complete. */
    @Test
    fun aConnectionClosedUnderAnOpenChannelIsNoOrderlyEndForIt() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            val here = async { ours.receiveAll() }
            for (i in 1..20) ours.send("$i").orFail()
            p.alice.close()
            val received = theirs.receiveAll()
            assertEquals((1..20).map { "$it" }, received.texts)
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Peer), received.end)
            assertEquals(DataChannelState.Closed(ChannelEnd.ConnectionEnded(Side.Peer)), theirs.state.value)
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), here.await().end)
            assertEquals(DataChannelState.Closed(ChannelEnd.ConnectionEnded(Side.Here)), ours.state.value)
        }

    /** The peer's close ends this side as its own would: every call says so, nothing is held, and nothing changes it afterwards. */
    @Test
    fun thePeersCloseIsTheEndHereToo() =
        sessionTest {
            val p = pair()
            p.alice.createDataChannel().orFail()
            p.negotiate()
            TwoPeers.connected(p.bob)
            p.alice.close()
            assertEquals(PeerConnectionState.Closed(Side.Peer), p.bob.connectionState.first { it is PeerConnectionState.Closed })
            assertEquals(Negotiation.Closed, p.bob.negotiation.value)
            assertEquals(NegotiationNeed.NotNeeded, p.bob.negotiationNeeded.value)
            val calls =
                listOf<suspend () -> Outcome<*, Failure>>(
                    { p.bob.createOffer() },
                    { p.bob.createAnswer() },
                    { p.bob.setLocalDescription() },
                    { p.bob.createDataChannel() },
                    { p.bob.rollback() },
                )
            for (call in calls) assertEquals<Failure>(Ended(ConnectionEnd.Closed(Side.Peer)), failureOf { call() })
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
            assertEquals(PeerConnectionState.Closed(Side.Peer), p.bob.connectionState.value, "the first end stands")
        }

    /** The peer hangs up as every client does. The code that serves it is only waiting, and calls nothing. */
    @Test
    fun aPeerThatClosesEndsWhatServesItAndNothingIsHeldForIt() =
        sessionTest {
            val p = pair()
            val chat = p.alice.createDataChannel().orFail()
            val ends = ArrayList<ChannelEnd>()
            val serving =
                async {
                    coroutineScope {
                        for (channel in p.bob.incomingDataChannels) launch { ends += channel.receiveEach { } }
                    }
                }
            p.negotiate()
            chat.send("hello").orFail()
            chat.awaitBufferedAmountLow().orFail()
            val closedAt = currentTime
            p.alice.close()
            serving.await()
            assertEquals(listOf<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Peer)), ends)
            assertEquals<PeerConnectionState>(PeerConnectionState.Closed(Side.Peer), p.bob.connectionState.value)
            testScheduler.advanceTimeBy(100)
            assertEquals(emptySet(), p.net.openEnds)
            assertTrue(currentTime - closedAt <= 3_000, "after ${currentTime - closedAt} ms, and not after the patience for a lost path")
        }

    /** Only the application can bring the connection back, so whoever sends is told, before the first connection and after. */
    @Test
    fun aSendOnAConnectionThatIsLostThrowsAndWorksAgainAfterARestart() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            val lost = VirtualDatagramNet.DropRule { _, _, _ -> true }
            p.net.net.dropRule = lost
            val early = async { failureOf { ours.send("early") } }
            val received = ArrayList<String>()
            backgroundScope.launch { for (c in p.bob.incomingDataChannels) c.receiveEach { received += it.contentAsString() } }
            p.negotiate()
            val failure = TwoPeers.lost(p.alice)
            assertIs<IceFailureReason>(assertIs<PeerConnectionFailureReason.Ice>(failure).why)
            assertEquals<Failure>(PathLost(failure), early.await())
            assertEquals<Failure>(PathLost(failure), failureOf { ours.send("early") })
            assertEquals(DataChannelState.Connecting, ours.state.value, "the channel is not over")

            suspend fun mend() {
                p.net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
                p.alice.restartIce()
                p.negotiate()
                TwoPeers.connected(p.alice)
            }
            mend()
            ours.send("first").orFail()
            p.net.net.dropRule = lost
            val waiting = List(40) { async { ours.send("m".repeat(60_000)) } }
            val again = PathLost(TwoPeers.lost(p.alice))
            val outcomes = waiting.map { it.await() }
            val notSent = outcomes.mapNotNull { it.failureOrNull() }
            assertTrue(notSent.isNotEmpty(), "there was no room for all")
            assertEquals(List(notSent.size) { again }, notSent)
            assertEquals<Failure>(again, failureOf { ours.send("while it is down") })
            mend()
            ours.send("last").orFail()
            testScheduler.advanceTimeBy(60_000)
            assertEquals("first", received.first())
            assertEquals("last", received.last())
            assertEquals(outcomes.count { it.failureOrNull() == null } + 2, received.size, "what was taken arrives, and nothing else")
        }

    @Test
    fun aChannelThatCannotBeOpenedSaysSoTheSameWayEarlyAndLate() =
        sessionTest {
            val p = pair()
            val taken = DataChannelConfig(label = "mine", identity = ChannelIdentity.Negotiated(StreamId(7)))
            p.alice.createDataChannel(taken).orFail()
            val early = p.alice.createDataChannel(taken).orFail()
            p.negotiate()
            TwoPeers.connected(p.alice)
            val late = p.alice.createDataChannel(taken).orFail()
            val refused = DataChannelOpenRefusal.StreamIdInUse(StreamId(7))
            for (channel in listOf(early, late)) {
                val end = ChannelEnd.Refused(refused)
                assertEquals<ChannelEnd>(
                    end,
                    (channel.state.first { it is DataChannelState.Closed } as DataChannelState.Closed).end,
                )
                assertEquals<Failure>(ChannelOver(end), failureOf { channel.send("x") })
                assertEquals<ChannelEnd>(end, channel.receiveAll().end)
            }
        }

    @Test
    fun aMessageThePeerDoesNotTakeIsRefusedAndTheChannelGoesOn() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val limit = (p.alice.peerMessageLimit.value as com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit.Advertised).bytes
            val reason = assertIs<MessageTooLarge>(failureOf { ours.send("m".repeat(limit.toInt() + 1)) }).why
            assertEquals<MessageRefusedReason>(MessageRefusedReason.ExceedsAdvertisedLimit(limit + 1, limit), reason)
            ours.send("small").orFail()
            assertEquals(
                "small",
                p.bob.incomingDataChannels
                    .receive()
                    .nextText(),
            )
        }

    /** Closed before it was open: it never opens at the peer, and the connection does without it. */
    @Test
    fun oneThatIsClosedBeforeItIsOpenIsOverAtOnce() =
        sessionTest {
            val p = pair()
            val given = p.alice.createDataChannel(DataChannelConfig(label = "given up")).orFail()
            val waiting = async { given.receiveAll() }
            given.close()
            assertEquals(DataChannelState.Closed(ChannelEnd.Closed(Side.Here)), given.state.value)
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Here), waiting.await().end)
            assertEquals<Failure>(ChannelOver(ChannelEnd.Closed(Side.Here)), failureOf { given.send("x") })
            p.negotiate()
            TwoPeers.connected(p.alice)
        }

    /** The memory is given back when the block ends, whatever the block does, and one that throws has had its message. */
    @Test
    fun aMessageIsLentForTheBlockAndACopyIsKept() =
        sessionTest {
            val p = pair()
            val ours = p.alice.createDataChannel().orFail()
            p.negotiate()
            val theirs = p.bob.incomingDataChannels.receive()
            for (i in 1..3) ours.send(bufferOf("bytes $i")).orFail()
            ours.send("text").orFail()
            ours.close()
            val lent = ArrayList<ReceivedMessage>()
            val copies = ArrayList<ReadBuffer>()
            assertFailsWith<ArithmeticException> {
                theirs.receiveEach {
                    lent += it
                    throw ArithmeticException("the block's own")
                }
            }
            val end =
                theirs.receiveEach {
                    lent += it
                    if (it is ReceivedMessage.Binary) copies += it.copy()
                }
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), end)
            assertEquals(4, lent.size)
            for (message in lent.filterIsInstance<ReceivedMessage.Binary>()) {
                assertEquals(7, message.size)
                assertFailsWith<LentAfterScope> { message.bytes.remaining }
            }
            assertEquals("text", (lent.last() as ReceivedMessage.Text).text)
            assertEquals(listOf("bytes 2", "bytes 3"), copies.map { it.readText(it.remaining()) })
            copies.forEach { it.freeIfNeeded() }
        }

    private fun bufferOf(text: String) =
        BufferFactory.managed().allocate(text.length.bytes, ByteOrder.BIG_ENDIAN).also {
            it.writeText(text)
            it.resetForRead()
        }
}

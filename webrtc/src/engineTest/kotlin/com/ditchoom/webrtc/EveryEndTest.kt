package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A connection that ends in the middle of its work, in every way it can, has given everything back on both sides ([sessionTest]). */
class EveryEndTest {
    /** Both directions are full: alice's application sends more than bob's reads, and what he had not read is with him. */
    private class Busy(
        val test: TestScope,
    ) {
        val net = test.testNet(latency = 10.milliseconds)
        val alicesScope: CoroutineScope = test.backgroundScope + Job(test.backgroundScope.coroutineContext.job)
        val alice = session(alicesScope, net, GenerationalGathering(ALICE, 4000))
        val bob = session(test.backgroundScope, net, GenerationalGathering(BOB, 5000))

        suspend fun talk() {
            test.backgroundScope.launch { bob.hearAll(alice.localIceCandidates) }
            test.backgroundScope.launch { alice.hearAll(bob.localIceCandidates) }
            val ours = alice.createDataChannel(DataChannelConfig(label = "numbers")).orFail()
            alice.offerTo(bob)
            bob.answerTo(alice)
            ours.send("first").orFail()
            val theirs = bob.incomingDataChannels.receive()
            theirs.nextText()
            for (channel in listOf(ours, theirs)) {
                test.backgroundScope.launch {
                    // Its end is what this is about: the send that meets it answers so, and the rest follow.
                    repeat(MESSAGES) { channel.send(message()).getOrElse { return@launch } }
                }
            }
            // One that nobody ever takes.
            alice
                .createDataChannel(DataChannelConfig(label = "not taken"))
                .orFail()
                .send(message())
                .orFail()
            test.testScheduler.advanceTimeBy(500.milliseconds)
            test.testScheduler.runCurrent()
        }

        private fun message() =
            BufferFactory.managed().allocate(MESSAGE.bytes, ByteOrder.BIG_ENDIAN).also {
                repeat(MESSAGE) { i -> it.writeByte(i.toByte()) }
                it.resetForRead()
            }

        fun silence() {
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
        }

        /** What the first session has, or the second. */
        fun leftOf(session: Int): List<String> =
            test.coroutineContext.held
                .left()
                .filter { "session $session" in it || "the end" in it && (if (session == 1) ALICE else BOB) in it }

        suspend fun untilOver(pc: NativePeerConnection) =
            pc.connectionState.first { it is PeerConnectionState.Failed || it is PeerConnectionState.Closed }
    }

    private fun ends(how: suspend Busy.() -> Unit) =
        sessionTest {
            val busy = Busy(this)
            busy.talk()
            assertTrue(coroutineContext.held.left().any { "memory" in it }, "something is under way: ${coroutineContext.held.left()}")
            busy.how()
        }

    @Test
    fun weClose() =
        ends {
            alice.close()
            untilOver(bob)
        }

    @Test
    fun thePeerCloses() =
        ends {
            bob.close()
            untilOver(alice)
        }

    @Test
    fun bothCloseAtOnce() =
        ends {
            test.launch { alice.close() }
            bob.close()
        }

    @Test
    fun thePeerIsSilent() =
        ends {
            silence()
            untilOver(alice)
            untilOver(bob)
        }

    @Test
    fun weCloseInTheSilence() =
        ends {
            silence()
            alice.close()
        }

    @Test
    fun theScopeIsCancelled() =
        ends {
            alicesScope.coroutineContext.job.cancelAndJoin()
            assertEquals(emptyList(), leftOf(1))
        }

    /** The new generation is on its way, and nobody has answered it. */
    @Test
    fun theScopeIsCancelledDuringARestart() =
        ends {
            val waiting = alice.createDataChannel(DataChannelConfig(label = "waits")).orFail()
            alice.restartIce()
            alice.offerTo(bob)
            assertEquals(SignalingState.HaveLocalOffer, alice.negotiation.value.state)
            alicesScope.coroutineContext.job.cancelAndJoin()
            assertEquals(emptyList(), leftOf(1))
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), waiting.awaitClosed())
        }

    /**
     * A channel waits for its connection, with a sender and a reader on it, and the scope is cancelled: after each step of the signalling, and then
     * at each millisecond until the connection is up.
     */
    @Test
    fun theScopeIsCancelledDuringTheSetup() =
        sessionTest {
            var moment = 0
            do {
                val net = testNet(latency = 1.milliseconds)
                val scope = backgroundScope + Job(backgroundScope.coroutineContext.job)
                // As an application has it: a session that has not begun ends with its scope as well.
                val webRtc = webRtcIn(net, scope, { _, _, _ -> GenerationalGathering(ALICE, 4000) })
                val alice = webRtc.peerConnection().orFail() as NativePeerConnection
                val hers = coroutineContext.held.sessions
                val bob = session(backgroundScope, net, GenerationalGathering(BOB, 5000))
                backgroundScope.launch { bob.hearAll(alice.localIceCandidates) }
                backgroundScope.launch { alice.hearAll(bob.localIceCandidates) }
                val channel = alice.createDataChannel(DataChannelConfig(label = "waits")).orFail()
                val sent = async { channel.send("waits") }
                val read = async { channel.receiveEach { } }
                testScheduler.runCurrent()
                if (moment > 0) alice.offerTo(bob)
                if (moment > 1) bob.answerTo(alice)
                if (moment > 2) testScheduler.advanceTimeBy((moment - 2).milliseconds)
                testScheduler.runCurrent()
                val isUp = channel.state.value is DataChannelState.Open
                scope.coroutineContext.job.cancelAndJoin()
                assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), read.await(), "moment $moment")
                val send = sent.await() // a text that waited is the sender's until then
                if (!isUp) assertNotNull(send.failureOrNull(), "moment $moment")
                val held = coroutineContext.held
                assertEquals(emptyList(), held.left().filter { "session $hers" in it || "the end" in it && ALICE in it }, "moment $moment")
                bob.close()
                moment++
            } while (!isUp)
            assertTrue(moment > 4, "it was up at once")
        }

    /** Its sockets and keys are gone, and the messages are the scope's to give back. */
    @Test
    fun thePeerClosesAndThenTheScopeIsCancelled() =
        ends {
            bob.close()
            untilOver(alice)
            test.testScheduler.advanceTimeBy(PeerConnectionConfig.Default.gracefulShutdownTimeout + 1.seconds)
            assertTrue(leftOf(1).any { "SCTP" in it }, "nothing was unread")
            alicesScope.coroutineContext.job.cancelAndJoin()
            assertEquals(emptyList(), leftOf(1))
        }

    @Test
    fun aRestartIsGivenUp() =
        ends {
            alice.restartIce()
            alice.setLocalDescription(SdpType.Offer, alice.createOffer().orFail().sdp).orFail()
            alice.rollback().orFail()
        }

    @Test
    fun aRestartIsNotAnswered() =
        ends {
            alice.restartIce()
            alice.offerTo(bob)
            test.testScheduler.advanceTimeBy(40.seconds)
        }

    @Test
    fun aRestartIsAnsweredAndTheAnswerIsLost() =
        ends {
            alice.restartIce()
            alice.offerTo(bob)
            bob.setLocalDescription(SdpType.Answer, bob.createAnswer().orFail().sdp).orFail()
        }

    /** What had arrived and was not read is the application's until it closes the connection, also when the peer has ended it. */
    @Test
    fun thePeerClosesAndWhatIsUnreadGoesBackWithOurClose() =
        ends {
            bob.close()
            untilOver(alice)
            test.testScheduler.advanceTimeBy(PeerConnectionConfig.Default.gracefulShutdownTimeout + 1.seconds)
            val held = test.coroutineContext.held
            val (memory, rest) = held.left().partition { "memory" in it }
            assertEquals(listOf("SCTP memory of session 1"), memory.map { it.substringAfter("the ") })
            assertEquals(1, rest.size, "the scope knows that it is not closed, and nothing else is left: $rest")
            alice.close()
            test.testScheduler.runCurrent()
            assertEquals(emptyList(), held.left())
        }

    @Test
    fun onlySignallingOnOurSide() =
        sessionTest {
            val alice = session(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            alice.createDataChannel(DataChannelConfig(label = "waits")).orFail()
            alice.setLocalDescription(SdpType.Offer, alice.createOffer().orFail().sdp).orFail()
        }

    @Test
    fun onlySignallingOnBothSides() =
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            val bob = session(backgroundScope, net, GenerationalGathering(BOB, 5000))
            alice.createDataChannel(DataChannelConfig(label = "waits")).orFail()
            alice.offerTo(bob)
            bob.answerTo(alice)
            bob.connectionState.first { it is PeerConnectionState.Failed }
        }

    private companion object {
        const val MESSAGE = 5_000

        /** Twice what the peer takes without reading. */
        const val MESSAGES = 400
    }
}

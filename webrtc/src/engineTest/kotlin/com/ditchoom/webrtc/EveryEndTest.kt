package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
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
            val ours = alice.createDataChannel(DataChannelConfig(label = "numbers"))
            alice.offerTo(bob)
            bob.answerTo(alice)
            ours.send("first")
            val theirs = bob.incomingDataChannels.receive()
            theirs.nextText()
            for (channel in listOf(ours, theirs)) {
                test.backgroundScope.launch {
                    try {
                        repeat(MESSAGES) { channel.send(message()) }
                    } catch (_: WebRtcException) {
                        // Its end is what this is about.
                    }
                }
            }
            // One that nobody ever takes.
            alice.createDataChannel(DataChannelConfig(label = "not taken")).send(message())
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
            alice.setLocalDescription(SdpType.Offer, alice.createOffer().sdp)
            alice.rollback()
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
            bob.setLocalDescription(SdpType.Answer, bob.createAnswer().sdp)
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
            alice.createDataChannel(DataChannelConfig(label = "waits"))
            alice.setLocalDescription(SdpType.Offer, alice.createOffer().sdp)
        }

    @Test
    fun onlySignallingOnBothSides() =
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            val bob = session(backgroundScope, net, GenerationalGathering(BOB, 5000))
            alice.createDataChannel(DataChannelConfig(label = "waits"))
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

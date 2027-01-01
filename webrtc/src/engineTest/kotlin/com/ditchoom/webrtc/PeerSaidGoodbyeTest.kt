package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * A peer whose SHUTDOWN was heard has said goodbye, whatever is missing after it. Releases up to 0.35 shut their socket as soon as our SHUTDOWN ACK is
 * there, and their SHUTDOWN COMPLETE seldom gets out before: here bob is one of those. The way takes 10 ms in each direction.
 */
class PeerSaidGoodbyeTest {
    private class Quiet(
        val test: TestScope,
        val peers: TwoPeers,
        val chat: DataChannel,
    ) {
        /** Bob closes, and what he sends after this moment is lost: his SHUTDOWN is the last that is heard of him. */
        fun bobSaysOneWord() {
            val said = test.currentTime
            val bob = addressOf(BOB, 5000).toPeerKey()
            peers.net.net.dropRule = VirtualDatagramNet.DropRule { from, _, _ -> from == bob && test.currentTime > said }
            test.backgroundScope.launch { peers.bob.close() }
        }

        suspend fun end() =
            peers.alice.connectionState.first {
                it !is PeerConnectionState.Connected &&
                    it !is PeerConnectionState.NotAnswering
            }
    }

    private fun quiet(then: suspend Quiet.() -> Unit) =
        sessionTest {
            val peers = TwoPeers(backgroundScope, testNet(latency = 10.milliseconds))
            val chat = peers.connect()
            TwoPeers.echo(chat, "hello")
            delay(1_000) // everything is acknowledged
            Quiet(this, peers, chat).then()
        }

    /** Nothing is owed any more when the SHUTDOWN ACK goes out, so that is the end for the application; the repeats of it are not its business. */
    @Test
    fun theLastWordIsMissing() =
        quiet {
            val began = test.currentTime
            val heard = test.async { chat.receiveEach { } }
            bobSaysOneWord()
            assertEquals(PeerConnectionState.Closed(Side.Peer), end())
            assertEquals(10, test.currentTime - began)
            assertEquals(ChannelEnd.ConnectionEnded(Side.Peer), heard.await())
            assertEquals(10, test.currentTime - began)
        }

    /** Its ACK is lost on the way, and it hears the repeated one: the association outlives the connection's end as long as the farewell takes. */
    @Test
    fun theAcknowledgementGoesAgainAfterTheEnd() =
        quiet {
            val began = test.currentTime
            val alice = addressOf(ALICE, 4000).toPeerKey()
            peers.net.net.dropRule = VirtualDatagramNet.DropRule { from, _, _ -> from == alice && test.currentTime < began + 500 }
            peers.bob.close()
            assertEquals(PeerConnectionState.Closed(Side.Peer), peers.alice.connectionState.value)
            assertEquals(1_020, test.currentTime - began, "a second after the first one, and not at the end of his patience")
        }

    /** He goes without the acknowledgement of our last message. That it may be lost does not make a failure of his goodbye. */
    @Test
    fun ourLastMessageIsNotAcknowledged() =
        quiet {
            val began = test.currentTime
            chat.send("one more").orFail()
            bobSaysOneWord()
            assertEquals(PeerConnectionState.Closed(Side.Peer), end())
            assertTrue(test.currentTime - began <= 30_000, "as soon as the path is known to be lost: ${test.currentTime - began} ms")
        }

    /** A channel's [ChannelEnd.Closed] by [Side.Here] is the receipt for everything sent on it, and here nobody has signed one. */
    @Test
    fun noReceiptForWhatIsNotAcknowledged() =
        quiet {
            chat.send("one more").orFail()
            chat.close()
            bobSaysOneWord()
            assertEquals(PeerConnectionState.Closed(Side.Peer), end())
            assertEquals(
                ChannelEnd.ConnectionEnded(Side.Peer),
                (chat.state.first { it is DataChannelState.Closed } as DataChannelState.Closed).end,
            )
        }

    /** Their SHUTDOWNs pass each other on the way: each of them has closed, and neither has failed. */
    @Test
    fun bothCloseAtOnce() =
        quiet {
            val began = test.currentTime
            val his = test.launch { peers.bob.close() }
            peers.alice.close()
            his.join()
            assertEquals(PeerConnectionState.Closed(Side.Here), peers.alice.connectionState.value)
            assertEquals(PeerConnectionState.Closed(Side.Here), peers.bob.connectionState.value)
            assertEquals(20, test.currentTime - began)
        }

    /** His SHUTDOWN is here, and our ACK waits for our last message to be acknowledged: until it goes out the connection is not over, so we end it. */
    @Test
    fun weCloseBetweenHisShutdownAndOurAcknowledgement() =
        quiet {
            chat.send("one more").orFail()
            test.backgroundScope.launch { peers.bob.close() }
            delay(15)
            assertIs<PeerConnectionState.Connected>(peers.alice.connectionState.value)
            peers.alice.close()
            assertEquals(PeerConnectionState.Closed(Side.Here), peers.alice.connectionState.value)
            peers.bob.connectionState.first { it == PeerConnectionState.Closed(Side.Here) }
        }

    /** Once the end is told it stays, also when we close during the farewell. */
    @Test
    fun weCloseAfterHisEndWasTold() =
        quiet {
            bobSaysOneWord()
            assertEquals(PeerConnectionState.Closed(Side.Peer), end())
            peers.alice.close()
            assertEquals(PeerConnectionState.Closed(Side.Peer), peers.alice.connectionState.value)
        }

    /** The same while a restart waits for his answer, which will not come. */
    @Test
    fun aRestartWaitsForHisAnswer() =
        quiet {
            peers.alice.restartIce()
            peers.alice.offerTo(peers.bob)
            chat.send("one more").orFail()
            bobSaysOneWord()
            assertEquals(
                PeerConnectionState.Closed(Side.Peer),
                peers.alice.connectionState.first {
                    it is PeerConnectionState.Closed ||
                        it is PeerConnectionState.Failed
                },
            )
        }

    /** We close, and he never answers: that is our end and no failure, however long we were ready to wait. */
    @Test
    fun weCloseAndHearNothing() =
        sessionTest {
            val net = testNet()
            val patient = PeerConnectionConfig.Default.withGracefulShutdownTimeout(10.minutes)
            val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000), config = patient)
            val peers = TwoPeers(backgroundScope, net, alice, session(backgroundScope, net, GenerationalGathering(BOB, 5000)))
            peers.connect()
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
            alice.close()
            assertEquals(PeerConnectionState.Closed(Side.Here), alice.connectionState.value)
        }
}

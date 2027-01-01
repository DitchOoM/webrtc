package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What each call answers when it cannot do what it was asked, as this library's own stack meets it. */
class CallFailuresTest {
    @Test
    fun awaitingAConnectionThatIsClosedSaysHowItEnded() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.alice.close()
            assertEquals<Failure>(Ended(ConnectionEnd.Closed(Side.Here)), failureOf { p.alice.awaitConnected() })
        }

    @Test
    fun aDescriptionIsRefusedForTheStateThatItDoesNotFit() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            // Ours in the wrong state is the application's own mistake.
            val mistake = failureOf { p.alice.createAnswer() }
            assertIs<WrongState>(mistake)
            assertEquals(FailureKind.wrongCall, mistake.kind)
            // The peer's, out of turn, is the peer's.
            val theirs = failureOf { p.alice.setRemoteDescription(Description.Answer("v=0")) }
            assertIs<UnusableDescription>(theirs)
            assertEquals(FailureKind.peerBroken, theirs.kind)
        }

    @Test
    fun aBufferThatIsAwaitedOnAChannelThatIsOverSaysSo() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val chat = p.connect()
            p.alice.close()
            val over = assertIs<ChannelOver>(failureOf { chat.awaitBufferedAmountLow() })
            assertEquals(ChannelEnd.ConnectionEnded(Side.Here), over.end)
            assertEquals(FailureKind.stopped, over.kind)
        }

    @Test
    fun aLostPathIsToldToWhoeverSendsOrAwaitsTheBuffer() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val chat = p.connect()
            p.net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
            val lost = p.alice.connectionState.first { it is PeerConnectionState.Lost } as PeerConnectionState.Lost
            val sent = assertIs<PathLost>(failureOf { chat.send("into nothing") })
            assertEquals(lost.why, sent.why)
            // The message of a send that is answered so has not left, and it is said: nothing arrives twice when it is sent again.
            assertEquals(com.ditchoom.outcome.Delivery.Undelivered.NotSent, sent.delivery)
            assertEquals(FailureKind.noConnection, sent.kind)
            assertIs<PathLost>(failureOf { chat.send("again") })
            // The channel is open still, and awaiting an amount that is there already needs no path.
            assertTrue(chat.state.value is DataChannelState.Open)
        }

    @Test
    fun aChannelThatIsMadeOnAClosedConnectionIsNotMade() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.alice.close()
            assertEquals<Failure>(
                Ended(ConnectionEnd.Closed(Side.Here)),
                failureOf { p.alice.createDataChannel(DataChannelConfig(label = "late")) },
            )
        }
}

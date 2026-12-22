package com.ditchoom.webrtc

import com.ditchoom.webrtc.NegotiationNeed.Reason
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SendFailedException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** When the application is asked for an offer, and that it is asked again when the one it made came to nothing. */
class NegotiationNeededTest {
    private fun NativePeerConnection.needs(): Set<Reason> =
        when (val need = negotiationNeeded.value) {
            NegotiationNeed.NotNeeded -> emptySet()
            is NegotiationNeed.Needed -> need.reasons
        }

    @Test
    fun aFirstDataChannelNeedsAnOfferAndLaterOnesDoNot() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            assertEquals(emptySet(), p.alice.needs())
            p.alice.createDataChannel(DataChannelConfig(label = "one"))
            assertEquals(setOf(Reason.DataChannel), p.alice.needs())
            val offer = p.alice.setLocalDescription()
            assertEquals(emptySet(), p.alice.needs(), "it is made")
            p.alice.rollback()
            assertEquals(setOf(Reason.DataChannel), p.alice.needs(), "and taken back")
            p.alice.setLocalDescription()
            p.bob.createDataChannel(DataChannelConfig(label = "his"))
            p.bob.setRemoteDescription(offer)
            assertEquals(emptySet(), p.bob.needs(), "an answer will do")
            p.bob.rollback()
            p.negotiate()
            TwoPeers.connected(p.alice)
            assertEquals(emptySet(), p.alice.needs() + p.bob.needs())
            p.alice.createDataChannel(DataChannelConfig(label = "two"))
            assertEquals(emptySet(), p.alice.needs())
        }

    @Test
    fun aRestartIsNeededUntilItIsAgreed() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.alice.restartIce()
            assertEquals(emptySet(), p.alice.needs(), "there is nothing to restart")
            p.connect()
            p.alice.restartIce()
            assertEquals(setOf(Reason.IceRestart), p.alice.needs())
            p.alice.offerTo(p.bob)
            assertEquals(emptySet(), p.alice.needs())
            p.alice.rollback()
            p.bob.rollback()
            assertEquals(setOf(Reason.IceRestart), p.alice.needs())
            p.negotiate()
            assertEquals(emptySet(), p.alice.needs())
            p.alice.restartIce()
            p.alice.close()
            assertEquals(emptySet(), p.alice.needs(), "nothing is needed any more")
        }

    /** The collector makes an offer, and the peer's crosses it. While it is still at the first need, the second one comes: it is another. */
    @Test
    fun aNeedThatComesBackWhileTheFirstIsAnsweredIsNotLost() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            var answered = 0
            backgroundScope.launch {
                p.alice.negotiationNeeded.collect {
                    if (it !is NegotiationNeed.Needed) return@collect
                    answered++
                    p.alice.setLocalDescription()
                    if (answered == 1) p.alice.rollback()
                }
            }
            testScheduler.runCurrent()
            p.alice.createDataChannel(DataChannelConfig(label = "chat"))
            testScheduler.runCurrent()
            assertEquals(2, answered)
            assertIs<Negotiation.HaveLocalOffer>(p.alice.negotiation.value)
        }

    /** One type for a connection that is over, with why, and the channel's own exception has it as its cause. */
    @Test
    fun whatIsAskedOfAConnectionThatIsOverSaysHowItEnded() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            val channel = p.connect()
            p.alice.close()
            assertEquals(ConnectionEnd.Closed, assertFailsWith<PeerConnectionClosedException> { p.alice.createOffer() }.end)
            val failure = assertFailsWith<SendFailedException> { channel.send(DataChannelPayload.Text("late")) }
            assertEquals(ConnectionEnd.Closed, assertIs<PeerConnectionClosedException>(failure.cause).end)
        }
}

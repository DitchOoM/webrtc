package com.ditchoom.webrtc

import com.ditchoom.outcome.Failure
import com.ditchoom.webrtc.NegotiationNeed.Reason
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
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
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            assertEquals(emptySet(), p.alice.needs())
            p.alice.createDataChannel(DataChannelConfig(label = "one")).orFail()
            assertEquals(setOf(Reason.DataChannel), p.alice.needs())
            val offer = p.alice.setLocalDescription().orFail()
            assertEquals(emptySet(), p.alice.needs(), "it is made")
            p.alice.rollback().orFail()
            assertEquals(setOf(Reason.DataChannel), p.alice.needs(), "and taken back")
            p.alice.setLocalDescription().orFail()
            p.bob.createDataChannel(DataChannelConfig(label = "his")).orFail()
            p.bob.setRemoteDescription(offer).orFail()
            assertEquals(emptySet(), p.bob.needs(), "an answer will do")
            p.bob.rollback().orFail()
            p.negotiate()
            TwoPeers.connected(p.alice)
            assertEquals(emptySet(), p.alice.needs() + p.bob.needs())
            p.alice.createDataChannel(DataChannelConfig(label = "two")).orFail()
            assertEquals(emptySet(), p.alice.needs())
        }

    @Test
    fun aRestartIsNeededUntilItIsAgreed() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.alice.restartIce()
            assertEquals(emptySet(), p.alice.needs(), "there is nothing to restart")
            p.connect()
            p.alice.restartIce()
            assertEquals(setOf(Reason.IceRestart), p.alice.needs())
            p.alice.offerTo(p.bob)
            assertEquals(emptySet(), p.alice.needs())
            p.alice.rollback().orFail()
            p.bob.rollback().orFail()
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
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            var answered = 0
            backgroundScope.launch {
                p.alice.negotiationNeeded.collect {
                    if (it !is NegotiationNeed.Needed) return@collect
                    answered++
                    p.alice.setLocalDescription().orFail()
                    if (answered == 1) p.alice.rollback().orFail()
                }
            }
            testScheduler.runCurrent()
            p.alice.createDataChannel(DataChannelConfig(label = "chat")).orFail()
            testScheduler.runCurrent()
            assertEquals(2, answered)
            assertIs<Negotiation.HaveLocalOffer>(p.alice.negotiation.value)
        }

    /** One type for a connection that is over, with why, whichever call meets it. */
    @Test
    fun whatIsAskedOfAConnectionThatIsOverSaysHowItEnded() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val channel = p.connect()
            p.alice.close()
            assertEquals<Failure>(Ended(ConnectionEnd.Closed(Side.Here)), failureOf { p.alice.createOffer() })
            assertEquals<Failure>(ChannelOver(ChannelEnd.ConnectionEnded(Side.Here)), failureOf { channel.send("late") })
        }
}

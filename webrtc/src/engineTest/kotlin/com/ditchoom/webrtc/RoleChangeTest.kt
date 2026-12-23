package com.ditchoom.webrtc

import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An answer that is lost leaves one side with a session and the other with none, which is then free to choose the DTLS role anew. While no
 * handshake has completed there is nothing that would have to keep its role.
 */
class RoleChangeTest {
    /** [from] offers, [to] answers for itself only. */
    private suspend fun loseTheAnswer(
        from: NativePeerConnection,
        to: NativePeerConnection,
    ) {
        from.offerTo(to)
        val lost = to.createAnswer().sdp
        assertTrue("a=setup:active" in lost)
        to.setLocalDescription(SdpType.Answer, lost)
    }

    private suspend fun TestScope.theOtherWayRound(
        p: TwoPeers,
        loser: NativePeerConnection,
        winner: NativePeerConnection,
    ) {
        val channel = p.alice.createDataChannel(DataChannelConfig(label = "chat"))
        loseTheAnswer(from = loser, to = winner)
        testScheduler.runCurrent()
        winner.offerTo(loser)
        assertTrue("a=setup:active" in loser.answerTo(winner))
        TwoPeers.connected(p.alice)
        TwoPeers.connected(p.bob)
        assertEquals("through", TwoPeers.echo(channel, "through"))
    }

    @Test
    fun theAnswererThatWasNotHeardBecomesTheServer() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            theOtherWayRound(p, loser = p.alice, winner = p.bob)
        }

    @Test
    fun soItIsWithTheTwoExchanged() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            theOtherWayRound(p, loser = p.bob, winner = p.alice)
        }
}

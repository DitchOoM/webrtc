package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals

/** RFC 9429 section 4.1.10.1: a provisional answer starts the transport, and the final one ends the exchange. */
class ProvisionalAnswerTest {
    private suspend fun TestScope.answeredProvisionally(): Pair<TwoPeers, String> {
        val p = TwoPeers(backgroundScope, testNet())
        p.alice.offerTo(p.bob)
        val answer =
            p.bob
                .createAnswer()
                .orFail()
                .sdp
        p.bob.setLocalDescription(SdpType.PrAnswer, answer).orFail()
        p.alice.setRemoteDescription(SdpType.PrAnswer, answer).orFail()
        return p to answer
    }

    @Test
    fun theSessionIsConnectedBeforeTheFinalAnswerAndStaysSo() =
        sessionTest {
            val (p, _) = answeredProvisionally()
            val channel = p.alice.createDataChannel(DataChannelConfig(label = "early")).orFail()
            val before = TwoPeers.connected(p.alice)
            assertEquals("early", TwoPeers.echo(channel, "early"))
            assertEquals(SignalingState.HaveRemotePrAnswer, p.alice.negotiation.value.state)
            p.bob.answerTo(p.alice)
            testScheduler.runCurrent()
            assertEquals(SignalingState.Stable, p.alice.negotiation.value.state)
            assertEquals(before, p.alice.connectionState.value)
            assertEquals("late", TwoPeers.echo(channel, "late"))
        }

    /** One offer, two answerers: the second has another certificate, and there is one association to an offer. */
    @Test
    fun aFinalAnswerFromSomeoneElseIsRefused() =
        sessionTest {
            val (p, answer) = answeredProvisionally()
            TwoPeers.connected(p.alice)
            val own = valueOf(answer, "a=fingerprint:")
            val other = "sha-256 " + List(32) { "5A" }.joinToString(":")
            p.alice.setRemoteDescription(SdpType.Answer, answer.replace(own, other)).orFail()
            assertEquals(PeerConnectionFailureReason.Dtls(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity), TwoPeers.failed(p.alice))
        }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PeerChangesPortTest {
    /**
     * A translator gives the peer a new port in the middle of a session. What comes from it counts from the peer's next consent check
     * on (at most 6 s later, RFC 7675 section 4.1), and SCTP sends again what was dropped until then (after 1, 2 and 4 s).
     */
    @Test
    fun nothingIsLostWhenThePortChangesAtOnce() = portChangesAfter(0)

    @Test
    fun nothingIsLostWhenThePortChangesSoonAfterACheck() = portChangesAfter(1500)

    @Test
    fun nothingIsLostWhenThePortChangesHalfwayToTheNextCheck() = portChangesAfter(3000)

    @Test
    fun nothingIsLostWhenThePortChangesJustBeforeACheck() = portChangesAfter(4500)

    @Test
    fun nothingIsLostWhenThePortChangesAtTheLatestTimeOfACheck() = portChangesAfter(6000)

    private fun portChangesAfter(offset: Long) =
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, hostAt("10.0.0.1", 4000))
            val bob = session(backgroundScope, net, hostAt("10.0.0.2", 5000))
            backgroundScope.launch { alice.localIceCandidates.receiveAsFlow().collect { bob.addIceCandidate(it).orFail() } }
            backgroundScope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it).orFail() } }
            val channel = alice.createDataChannel(DataChannelConfig(label = "rebind")).orFail()
            val offer = alice.createOffer().orFail().sdp
            alice.setLocalDescription(SdpType.Offer, offer).orFail()
            bob.setRemoteDescription(SdpType.Offer, offer).orFail()
            val answer = bob.createAnswer().orFail().sdp
            bob.setLocalDescription(SdpType.Answer, answer).orFail()
            alice.setRemoteDescription(SdpType.Answer, answer).orFail()
            val incoming = bob.incomingDataChannels.receive()
            channel.send("before").orFail() // SCTP knows the round trip from here on
            assertEquals("before", incoming.nextText())
            delay(offset)

            net.net.rebind(addressOf("10.0.0.1", 4000).toPeerKey(), addressOf("10.0.0.77", 7777).toPeerKey())
            val at = currentTime
            val sent = List(5) { "after-$it" }
            for (text in sent) channel.send(text).orFail()
            val got = List(sent.size) { incoming.nextText() }
            assertEquals(sent, got)
            assertTrue(currentTime - at <= 7_100, "after ${currentTime - at} ms")
            incoming.send("answer").orFail()
            assertEquals("answer", channel.nextText())
        }
}

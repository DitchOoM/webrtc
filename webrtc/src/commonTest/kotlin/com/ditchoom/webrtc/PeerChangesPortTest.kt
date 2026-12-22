package com.ditchoom.webrtc

import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.send
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PeerChangesPortTest {
    /**
     * A translator gives the peer a new port in the middle of a session. What comes from it counts from the peer's next consent check
     * on (at most 6 s later, RFC 7675 section 4.1), and SCTP sends again what was dropped until then (after 1, 2 and 4 s).
     */
    @Test
    fun aDataChannelLosesNothingWhenATranslatorGivesThePeerAnotherPort() {
        for (offset in 0L..6_000L step 1_500L) {
            runTest {
                val net = testNet()
                val alice = NativePeerConnection(backgroundScope, net, hostAt("10.0.0.1", 4000))
                val bob = NativePeerConnection(backgroundScope, net, hostAt("10.0.0.2", 5000))
                backgroundScope.launch { alice.localIceCandidates.receiveAsFlow().collect { bob.addIceCandidate(it) } }
                backgroundScope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it) } }
                val channel = alice.createDataChannel(DataChannelConfig(label = "rebind"))
                val offer = alice.createOffer().sdp
                alice.setLocalDescription(SdpType.Offer, offer)
                bob.setRemoteDescription(SdpType.Offer, offer)
                val answer = bob.createAnswer().sdp
                bob.setLocalDescription(SdpType.Answer, answer)
                alice.setRemoteDescription(SdpType.Answer, answer)
                val incoming = bob.incomingDataChannels.receive()
                channel.send(DataChannelPayload.Text("before")) // SCTP knows the round trip from here on
                assertEquals("before", incoming.receive().first().contentAsString())
                delay(offset)

                net.net.rebind(addressOf("10.0.0.1", 4000).toPeerKey(), addressOf("10.0.0.77", 7777).toPeerKey())
                val at = currentTime
                val sent = List(5) { "after-$it" }
                for (text in sent) channel.send(DataChannelPayload.Text(text))
                val got =
                    incoming
                        .receive()
                        .take(sent.size)
                        .toList()
                        .map { it.contentAsString() }
                assertEquals(sent, got)
                assertTrue(currentTime - at <= 7_100, "after ${currentTime - at} ms")
                incoming.send(DataChannelPayload.Text("answer"))
                assertEquals("answer", channel.receive().first().contentAsString())
            }
        }
    }
}

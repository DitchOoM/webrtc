package com.ditchoom.webrtc.samples

import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.ReceivedOne
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.receiveOne
import com.ditchoom.webrtc.testsuite.harness.HarnessSupport
import com.ditchoom.webrtc.testsuite.harness.NatType
import com.ditchoom.webrtc.testsuite.harness.webRtcHarnessSupport
import com.ditchoom.webrtc.testsuite.harness.withWebRtcHarness
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

class HarnessSampleTest {
    @Test
    fun aMessageGetsThroughTwoNatsAndLoss() =
        runTest {
            val support = webRtcHarnessSupport()
            if (support is HarnessSupport.Unavailable) return@runTest println("skipped: ${support.reason}")
            withWebRtcHarness(scope = backgroundScope) {
                natType(NatType.Symmetric) // both peers behind a symmetric NAT (RFC 4787)
                relayOnly() // through the TURN server
                impaired(loss = 0.05)
                assertEquals("ping", roundTrip("ping"))
                assertNoBufferLeaks() // every buffer the scenario allocated came back
            }
        }

    /** The server of [EchoServer], as it is, against a client behind another NAT: both have what [com.ditchoom.webrtc.webRtc] gives an application. */
    @Test
    fun anApplicationsOwnCodeRunsOnTheKit() =
        runTest {
            val support = webRtcHarnessSupport()
            if (support is HarnessSupport.Unavailable) return@runTest println("skipped: ${support.reason}")
            withWebRtcHarness(scope = backgroundScope) {
                natType(NatType.PortRestrictedCone)
                val (here, there) = Signaling.pair()
                backgroundScope.launch { EchoServer(webRtcOfAnswerer()).serve(there) }

                val pc = webRtcOfOfferer().peerConnection().orFail()
                backgroundScope.launch { for (candidate in pc.localIceCandidates) here.send(candidate) }
                backgroundScope.launch {
                    here.receiveEach { signal ->
                        when (signal) {
                            is Signal.Describe -> pc.setRemoteDescription(signal.description).orFail()
                            is Signal.Trickle -> pc.addIceCandidate(signal.candidate).orFail()
                            is Signal.Unreadable -> fail("the peer sent something unreadable: ${signal.why}")
                        }
                    }
                }
                val question = pc.createDataChannel("question").orFail()
                here.send(pc.setLocalDescription().orFail())
                question.send("hi").orFail()
                val answer = question.receiveOne { (it as? ReceivedMessage.Text)?.text }
                assertEquals<ReceivedOne<String?>>(ReceivedOne.Message("echo: hi"), answer)
                pc.close()
            }
        }
}

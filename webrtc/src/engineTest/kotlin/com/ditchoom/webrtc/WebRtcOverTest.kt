package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What [webRtc] makes, with its defaults, on the virtual network. */
class WebRtcOverTest {
    private fun TestScope.on(
        net: com.ditchoom.datagramsim.VirtualIceNetwork,
        ip: String,
    ): WebRtc =
        webRtcOver(
            net.hostAt(addressOf(ip, 0).ip),
            backgroundScope,
            { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ip, 0))) } },
        )

    /** Names are published by default, so each side has ends for them beside those of its session. They all go with it, whoever ends it. */
    @Test
    fun whatASessionOpenedIsClosedWithItOnBothSides() =
        runTest {
            val net = testNet()
            val alice = on(net, ALICE).peerConnection()
            val bob = on(net, BOB).peerConnection()
            backgroundScope.launch { for (c in alice.localIceCandidates) bob.addIceCandidate(c) }
            backgroundScope.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c) }
            val chat = alice.createDataChannel("chat")
            bob.setRemoteDescription(alice.setLocalDescription())
            alice.setRemoteDescription(bob.setLocalDescription())
            chat.send("hello")
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
            assertTrue(net.openEnds.any { it.port.toInt() == 5353 }, "names have ends of their own: ${net.openEnds}")
            alice.close()
            assertIs<PeerConnectionState.Closed>(bob.connectionState.first { it is PeerConnectionState.Closed })
            testScheduler.advanceTimeBy(5.seconds)
            assertEquals(emptySet(), net.openEnds)
        }
}

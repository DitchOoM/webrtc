package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A description with the candidates in it, for signalling that carries nothing after it. */
class GatheredDescriptionTest {
    private val silent = addressOf("10.0.0.91", 3478)

    private fun candidatesOf(description: Description) = description.sdp.lines().filter { it.startsWith("a=candidate:") }

    @Test
    fun oneOfferAndOneAnswerAreEnough() =
        runTest {
            val net = testNet()
            val alice = NativePeerConnection(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            val bob = NativePeerConnection(backgroundScope, net, GenerationalGathering(BOB, 5000))
            val chat = alice.createDataChannel("chat")
            val offer = alice.setLocalDescriptionAndGather()
            assertIs<Description.Offer>(offer)
            assertEquals(1, candidatesOf(offer).size, offer.sdp)
            assertTrue("a=end-of-candidates" in offer.sdp.lines().map { it.trim() })
            bob.setRemoteDescription(offer)
            alice.setRemoteDescription(bob.setLocalDescriptionAndGather())
            chat.send("hello")
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
        }

    @Test
    fun aSilentServerCostsNoMoreThanThePatience() =
        runTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val alice = NativePeerConnection(backgroundScope, testNet(), plan)
            alice.createDataChannel("chat")
            val offer = alice.setLocalDescriptionAndGather(3.seconds)
            assertEquals(3_000, currentTime)
            assertEquals(1, candidatesOf(offer).size)
            assertTrue("a=end-of-candidates" !in offer.sdp, "it does not say that there are no more")
        }

    @Test
    fun whatBeginsNoGenerationWaitsForNothing() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val at = currentTime
            assertIs<Description.Offer>(p.alice.setLocalDescriptionAndGather())
            assertEquals(at, currentTime)
        }

    @Test
    fun aRestartGathersAgainAndLeavesOldCandidatesOut() =
        runTest {
            val net = testNet()
            val alice = NativePeerConnection(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            alice.createDataChannel("chat")
            alice.setLocalDescription() // its candidates are never read
            testScheduler.runCurrent()
            alice.restartIce()
            val offer = alice.setLocalDescriptionAndGather()
            assertEquals(1, candidatesOf(offer).size, offer.sdp)
            assertTrue(ufragOf(offer.sdp) in candidatesOf(offer).single(), offer.sdp)
        }

    @Test
    fun aConnectionThatEndsMeanwhileSaysSo() =
        runTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val alice = NativePeerConnection(backgroundScope, testNet(), plan)
            alice.createDataChannel("chat")
            val waiting = async { assertFailsWith<WebRtcException> { alice.setLocalDescriptionAndGather() } }
            launch { alice.close() }
            assertEquals<WebRtcErrorKind>(WebRtcErrorKind.Closed(Side.Here), waiting.await().kind)
        }
}

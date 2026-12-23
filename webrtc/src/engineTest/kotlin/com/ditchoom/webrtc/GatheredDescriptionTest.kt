package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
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
            val offer = assertIs<GatheredDescription.Complete>(alice.setLocalDescriptionWithCandidates()).description
            assertIs<Description.Offer>(offer)
            assertEquals(1, candidatesOf(offer).size, offer.sdp)
            assertTrue("a=end-of-candidates" in offer.sdp.lines().map { it.trim() })
            bob.setRemoteDescription(offer)
            alice.setRemoteDescription(bob.setLocalDescriptionWithCandidates().description)
            chat.send("hello")
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
        }

    @Test
    fun aSilentServerCostsNoMoreThanThePatience() =
        runTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val alice = NativePeerConnection(backgroundScope, testNet(), plan)
            alice.createDataChannel("chat")
            val offer = assertIs<GatheredDescription.Partial>(alice.setLocalDescriptionWithCandidates(3.seconds)).description
            assertEquals(3_000, currentTime)
            assertEquals(1, candidatesOf(offer).size)
            assertTrue("a=end-of-candidates" !in offer.sdp, "it does not say that there are no more")
        }

    /** The peer has them already, and the application may have lost the first text: they are all in this one again. */
    @Test
    fun whatBeginsNoGenerationWaitsForNothingAndIsCompleteAllTheSame() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val at = currentTime
            val again = assertIs<GatheredDescription.Complete>(p.alice.setLocalDescriptionWithCandidates())
            assertEquals(at, currentTime)
            assertEquals(1, candidatesOf(again.description).size)
        }

    /** An application that trickles as well, by mistake or for a reason: neither takes anything from the other. */
    @Test
    fun aLoopThatReadsTheCandidatesBesideItLosesNothingAndTakesNothing() =
        runTest {
            val hosts = List(6) { addressOf("10.0.$it.1", 4000) }
            val pc = NativePeerConnection(backgroundScope, testNet(), IceGatheringPolicy { GatherPlan(hosts) })
            val read = ArrayList<IceTrickle>()
            backgroundScope.launch { for (c in pc.localIceCandidates) read += c }
            val offer = assertIs<GatheredDescription.Complete>(pc.setLocalDescriptionWithCandidates())
            testScheduler.runCurrent()
            assertEquals(6, candidatesOf(offer.description).size)
            assertEquals(7, read.size, "six, and the end")
        }

    @Test
    fun noPatienceAtAllSaysThatItIsNotComplete() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            assertIs<GatheredDescription.Partial>(pc.setLocalDescriptionWithCandidates(Duration.ZERO))
            testScheduler.runCurrent()
            assertIs<GatheredDescription.Complete>(pc.setLocalDescriptionWithCandidates(Duration.ZERO))
        }

    @Test
    fun aCallerThatIsCancelledWhileItWaitsGetsWhatWasApplied() =
        runTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val pc = NativePeerConnection(backgroundScope, testNet(), plan)
            var got: GatheredDescription? = null
            val asking = launch { got = pc.setLocalDescriptionWithCandidates() }
            testScheduler.advanceTimeBy(1.seconds)
            asking.cancelAndJoin()
            val partial = assertIs<GatheredDescription.Partial>(got)
            assertEquals(1, candidatesOf(partial.description).size)
            assertIs<Negotiation.HaveLocalOffer>(pc.negotiation.value)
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
            val offer = alice.setLocalDescriptionWithCandidates().description
            assertEquals(1, candidatesOf(offer).size, offer.sdp)
            assertTrue(ufragOf(offer.sdp) in candidatesOf(offer).single(), offer.sdp)
        }

    @Test
    fun aConnectionThatEndsMeanwhileSaysSo() =
        runTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val alice = NativePeerConnection(backgroundScope, testNet(), plan)
            alice.createDataChannel("chat")
            val waiting = async { assertFailsWith<WebRtcException> { alice.setLocalDescriptionWithCandidates() } }
            launch { alice.close() }
            assertEquals<WebRtcErrorKind>(WebRtcErrorKind.Closed(Side.Here), waiting.await().kind)
        }
}

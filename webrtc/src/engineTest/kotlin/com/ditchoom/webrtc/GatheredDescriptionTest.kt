package com.ditchoom.webrtc

import com.ditchoom.outcome.Failure
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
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
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            val bob = session(backgroundScope, net, GenerationalGathering(BOB, 5000))
            val chat = alice.createDataChannel("chat").orFail()
            val offer = assertIs<GatheredDescription.Complete>(alice.setLocalDescriptionWithCandidates().orFail()).description
            assertIs<Description.Offer>(offer)
            assertEquals(1, candidatesOf(offer).size, offer.sdp)
            assertTrue("a=end-of-candidates" in offer.sdp.lines().map { it.trim() })
            bob.setRemoteDescription(offer).orFail()
            alice.setRemoteDescription(bob.setLocalDescriptionWithCandidates().orFail().description).orFail()
            chat.send("hello").orFail()
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
        }

    @Test
    fun aSilentServerCostsNoMoreThanThePatience() =
        sessionTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val alice = session(backgroundScope, testNet(), plan)
            alice.createDataChannel("chat").orFail()
            val offer = assertIs<GatheredDescription.Partial>(alice.setLocalDescriptionWithCandidates(3.seconds).orFail()).description
            assertEquals(3_000, currentTime)
            assertEquals(1, candidatesOf(offer).size)
            assertTrue("a=end-of-candidates" !in offer.sdp, "it does not say that there are no more")
        }

    /** The peer has them already, and the application may have lost the first text: they are all in this one again. */
    @Test
    fun whatBeginsNoGenerationWaitsForNothingAndIsCompleteAllTheSame() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val at = currentTime
            val again = assertIs<GatheredDescription.Complete>(p.alice.setLocalDescriptionWithCandidates().orFail())
            assertEquals(at, currentTime)
            assertEquals(1, candidatesOf(again.description).size)
        }

    /** An application that trickles as well, by mistake or for a reason: neither takes anything from the other. */
    @Test
    fun aLoopThatReadsTheCandidatesBesideItLosesNothingAndTakesNothing() =
        sessionTest {
            val hosts = List(6) { addressOf("10.0.$it.1", 4000) }
            val pc = session(backgroundScope, testNet(), IceGatheringPolicy { GatherPlan(hosts) })
            val read = ArrayList<IceTrickle>()
            backgroundScope.launch { for (c in pc.localIceCandidates) read += c }
            val offer = assertIs<GatheredDescription.Complete>(pc.setLocalDescriptionWithCandidates().orFail())
            testScheduler.runCurrent()
            assertEquals(6, candidatesOf(offer.description).size)
            assertEquals(7, read.size, "six, and the end")
        }

    @Test
    fun noPatienceAtAllSaysThatItIsNotComplete() =
        sessionTest {
            val pc = session(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            assertIs<GatheredDescription.Partial>(pc.setLocalDescriptionWithCandidates(Duration.ZERO).orFail())
            testScheduler.runCurrent()
            assertIs<GatheredDescription.Complete>(pc.setLocalDescriptionWithCandidates(Duration.ZERO).orFail())
        }

    @Test
    fun aCallerThatIsCancelledWhileItWaitsGetsWhatWasApplied() =
        sessionTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val pc = session(backgroundScope, testNet(), plan)
            var got: GatheredDescription? = null
            val asking = launch { got = pc.setLocalDescriptionWithCandidates().orFail() }
            testScheduler.advanceTimeBy(1.seconds)
            asking.cancelAndJoin()
            val partial = assertIs<GatheredDescription.Partial>(got)
            assertEquals(1, candidatesOf(partial.description).size)
            assertIs<Negotiation.HaveLocalOffer>(pc.negotiation.value)
        }

    @Test
    fun aRestartGathersAgainAndLeavesOldCandidatesOut() =
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            alice.createDataChannel("chat").orFail()
            alice.setLocalDescription().orFail() // its candidates are never read
            testScheduler.runCurrent()
            alice.restartIce()
            val offer = alice.setLocalDescriptionWithCandidates().orFail().description
            assertEquals(1, candidatesOf(offer).size, offer.sdp)
            assertTrue(ufragOf(offer.sdp) in candidatesOf(offer).single(), offer.sdp)
        }

    @Test
    fun aConnectionThatEndsMeanwhileSaysSo() =
        sessionTest {
            val plan = IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000)), stunServers = listOf(silent)) }
            val alice = session(backgroundScope, testNet(), plan)
            alice.createDataChannel("chat").orFail()
            val waiting = async { failureOf { alice.setLocalDescriptionWithCandidates() } }
            launch { alice.close() }
            assertEquals<Failure>(Ended(ConnectionEnd.Closed(Side.Here)), waiting.await())
        }
}

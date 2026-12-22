package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sdp.Mid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What one side trickles, and who reads it. */
class TricklingTest {
    private fun TestScope.told(pc: RtcPeerConnection): List<IceTrickle> {
        val all = ArrayList<IceTrickle>()
        backgroundScope.launch { pc.localIceCandidates.receiveAsFlow().collect { all += it } }
        return all
    }

    private fun ends(all: List<IceTrickle>) = all.filterIsInstance<IceTrickle.EndOfCandidates>().map { it.generation }

    @Test
    fun aCandidateSaysWhatItBelongsToAndTheEndComesLastInEachGeneration() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val pc = NativePeerConnection(backgroundScope, p.net, GenerationalGathering("10.0.0.3", 4000))
            val told = told(pc)
            val first = CandidateGeneration.Tagged(Ufrag(ufragOf(pc.setLocalDescription().sdp)))
            testScheduler.runCurrent()
            assertEquals(2, told.size, "$told")
            val candidate = assertIs<IceTrickle.Candidate>(told[0])
            assertEquals(MediaSection.ByMid(Mid("0")), candidate.section)
            assertEquals(first, candidate.generation)
            assertEquals(IceTrickle.EndOfCandidates(first), told[1])
            pc.restartIce()
            val second = CandidateGeneration.Tagged(Ufrag(ufragOf(pc.setLocalDescription().sdp)))
            testScheduler.runCurrent()
            assertEquals(listOf(first, second), ends(told))
            assertEquals(4, told.size, "$told")
        }

    /** The servers decide when: one that never answers has its time, and only then is it the end. */
    @Test
    fun theEndWaitsForTheServers() =
        runTest {
            val silent = addressOf("10.0.0.91", 3478)
            val pc =
                NativePeerConnection(
                    backgroundScope,
                    testNet(),
                    IceGatheringPolicy {
                        GatherPlan(
                            listOf(addressOf(ALICE, 4000)),
                            stunServers = listOf(silent),
                            turnServers = listOf(TurnServer(silent, "user", "secret")),
                        )
                    },
                )
            val told = told(pc)
            pc.setLocalDescription()
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            assertEquals(1, told.size)
            assertEquals(emptyList(), ends(told))
            testScheduler.advanceTimeBy(120_000)
            testScheduler.runCurrent()
            assertEquals(1, ends(told).size, "at $currentTime")
            assertIs<IceTrickle.EndOfCandidates>(told.last())
        }

    @Test
    fun aGenerationWithoutCandidatesHasAnEndToo() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), IceGatheringPolicy { GatherPlan(emptyList()) })
            val told = told(pc)
            pc.setLocalDescription()
            testScheduler.runCurrent()
            assertIs<IceTrickle.EndOfCandidates>(told.single())
        }

    @Test
    fun aCandidateForAnotherTransportIsReportedAndNotUsed() =
        runTest {
            val net = testNet()
            val alice = NativePeerConnection(backgroundScope, net, hostAt(ALICE, 4000))
            val bob = NativePeerConnection(backgroundScope, net, hostAt(BOB, 5000))
            val dropped = ArrayList<SessionDiagnostic>()
            backgroundScope.launch { bob.diagnostics.collect { dropped += it } }
            val line = "candidate:1 1 udp 2130706431 $ALICE 4000 typ host"
            val early = IceTrickle.Candidate(line, MediaSection.ByIndex(1), CandidateGeneration.Untagged)
            bob.addIceCandidate(early)
            bob.setRemoteDescription(alice.setLocalDescription())
            alice.setRemoteDescription(bob.setLocalDescription())
            bob.addIceCandidate(IceTrickle.Candidate(line, MediaSection.ByMid(Mid("video")), CandidateGeneration.Untagged))
            testScheduler.runCurrent()
            assertEquals<List<SessionDiagnostic>>(
                List(2) {
                    SessionDiagnostic.RemoteCandidateDiscarded(line, CandidateDiscardReason.OtherTransport)
                },
                dropped,
            )
            assertEquals(PeerConnectionState.Connecting, bob.connectionState.value)
            bob.addIceCandidate(IceTrickle.Candidate(line, MediaSection.ByMid(Mid("0")), CandidateGeneration.Untagged))
            bob.addIceCandidate(IceTrickle.EndOfCandidates(CandidateGeneration.Untagged))
            TwoPeers.connected(bob)
        }

    /** Two readers share them out, as with any channel; the second disturbs neither the first nor the application's scope. */
    @Test
    fun aSecondReaderHarmsNobody() =
        runTest {
            val app = CoroutineScope(coroutineContext + Job(coroutineContext.job)) // an ordinary one: whatever fails in it cancels it
            val pc = NativePeerConnection(app, testNet(), GenerationalGathering(ALICE, 4000))
            val told = ArrayList<IceTrickle>()
            repeat(2) { app.launch { for (candidate in pc.localIceCandidates) told += candidate } }
            testScheduler.runCurrent()
            pc.setLocalDescription()
            testScheduler.runCurrent()
            assertEquals(2, told.size, "each once: $told")
            assertTrue(app.isActive)
            assertEquals(PeerConnectionState.Connecting, pc.connectionState.value)
            pc.close()
            testScheduler.runCurrent()
            assertTrue(pc.localIceCandidates.isClosedForReceive)
            app.cancel()
        }

    /** What happened before anybody read is kept, and who reads next goes on where the last one stopped. */
    @Test
    fun readersTakeTurns() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            pc.setLocalDescription()
            testScheduler.runCurrent()
            assertIs<IceTrickle.Candidate>(pc.localIceCandidates.receive())
            assertIs<IceTrickle.EndOfCandidates>(pc.localIceCandidates.receive())
            val waits = async { pc.localIceCandidates.toList() }
            testScheduler.runCurrent()
            assertTrue(waits.isActive)
            pc.close()
            assertEquals(emptyList(), waits.await(), "and the end is an end, not a failure")
        }

    /** A restart that is rolled back takes back what it gathered and nobody read. What the session has in use stays, in its order. */
    @Test
    fun aRestartThatIsRolledBackLeavesTheOthers() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            val pc = NativePeerConnection(backgroundScope, p.net, GenerationalGathering("10.0.0.3", 6000))
            pc.createDataChannel()
            val offer = pc.setLocalDescription()
            p.bob.setRemoteDescription(offer)
            pc.setRemoteDescription(p.bob.setLocalDescription())
            testScheduler.runCurrent()
            pc.restartIce()
            pc.setLocalDescription()
            testScheduler.runCurrent()
            pc.rollback()
            val first = CandidateGeneration.Tagged(Ufrag(ufragOf(offer.sdp)))
            assertEquals(first, assertIs<IceTrickle.Candidate>(pc.localIceCandidates.receive()).generation)
            assertEquals(IceTrickle.EndOfCandidates(first), pc.localIceCandidates.receive())
            assertTrue(pc.localIceCandidates.isEmpty)
        }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sdp.Mid
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What one side trickles, and who reads it. */
class TricklingTest {
    private fun TestScope.told(pc: RtcPeerConnection): List<IceTrickle> {
        val all = ArrayList<IceTrickle>()
        backgroundScope.launch { pc.localIceCandidates.collect { all += it } }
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

    @Test
    fun aSecondReaderIsRefusedAndTheFirstGoesOn() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            val told = told(pc)
            testScheduler.runCurrent()
            assertFailsWith<EventQueueInUseException> { pc.localIceCandidates.collect { } }
            assertFailsWith<EventQueueInUseException> { pc.localIceCandidates.consumeAsFlow().first() }
            pc.setLocalDescription()
            testScheduler.runCurrent()
            assertEquals(2, told.size, "the first one has got everything")
            pc.close()
            testScheduler.runCurrent()
            pc.localIceCandidates.collect { error("nothing is left") }
        }

    /** What happened before anybody read is kept, and who reads next goes on where the last one stopped. */
    @Test
    fun readersTakeTurns() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            pc.setLocalDescription()
            testScheduler.runCurrent()
            assertIs<IceTrickle.Candidate>(pc.localIceCandidates.consumeAsFlow().first())
            assertIs<IceTrickle.EndOfCandidates>(pc.localIceCandidates.consumeAsFlow().first())
            val waits = async { pc.localIceCandidates.collect { } }
            testScheduler.runCurrent()
            assertTrue(waits.isActive)
            pc.close()
            waits.await()
        }
}

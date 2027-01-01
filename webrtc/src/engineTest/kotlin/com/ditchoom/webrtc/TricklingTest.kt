package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.FoundServer
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.LaterServers
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sdp.Mid
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What one side trickles, and who reads it. */
class TricklingTest {
    private fun TestScope.told(pc: PeerConnection): List<IceTrickle> {
        val all = ArrayList<IceTrickle>()
        backgroundScope.launch { pc.localIceCandidates.receiveAsFlow().collect { all += it } }
        return all
    }

    private fun ends(all: List<IceTrickle>) = all.filterIsInstance<IceTrickle.EndOfCandidates>().map { it.generation }

    @Test
    fun aCandidateSaysWhatItBelongsToAndTheEndComesLastInEachGeneration() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val pc = session(backgroundScope, p.net, GenerationalGathering("10.0.0.3", 4000))
            val told = told(pc)
            val first = CandidateGeneration.Tagged(Ufrag(ufragOf(pc.setLocalDescription().orFail().sdp)))
            testScheduler.runCurrent()
            assertEquals(2, told.size, "$told")
            val candidate = assertIs<IceTrickle.Candidate>(told[0])
            assertEquals(MediaSection.ByMid(Mid("0")), candidate.section)
            assertEquals(first, candidate.generation)
            assertEquals(IceTrickle.EndOfCandidates(first), told[1])
            pc.restartIce()
            val second = CandidateGeneration.Tagged(Ufrag(ufragOf(pc.setLocalDescription().orFail().sdp)))
            testScheduler.runCurrent()
            assertEquals(listOf(first, second), ends(told))
            assertEquals(4, told.size, "$told")
        }

    /** The servers decide when: one that never answers has its time, and only then is it the end. */
    @Test
    fun theEndWaitsForTheServers() =
        sessionTest {
            val silent = addressOf("10.0.0.91", 3478)
            val pc =
                session(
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
            pc.setLocalDescription().orFail()
            testScheduler.advanceTimeBy(1_000)
            testScheduler.runCurrent()
            assertEquals(1, told.size)
            assertEquals(emptyList(), ends(told))
            testScheduler.advanceTimeBy(120_000)
            testScheduler.runCurrent()
            assertEquals(1, ends(told).size, "at $currentTime")
            assertIs<IceTrickle.EndOfCandidates>(told.last())
        }

    /** The name of a server is not known yet: both sides are connected over their own addresses meanwhile, and end without waiting for it. */
    @Test
    fun aNameThatIsNotKnownYetHoldsUpNoConnection() =
        sessionTest {
            val net = testNet()
            var lookups = 0
            val given = ArrayList<(FoundServer) -> Unit>()

            fun on(ip: String) =
                session(
                    backgroundScope,
                    net,
                    IceGatheringPolicy {
                        val later =
                            LaterServers.LookedUp { found ->
                                lookups++
                                given += found
                                try {
                                    awaitCancellation()
                                } finally {
                                    lookups--
                                }
                            }
                        GatherPlan(listOf(addressOf(ip, 4000)), later = later)
                    },
                )
            val alice = on(ALICE)
            val bob = on(BOB)
            val told = ArrayList<IceTrickle>()
            backgroundScope.launch {
                for (candidate in alice.localIceCandidates) {
                    told += candidate
                    bob.addIceCandidate(candidate).orFail()
                }
            }
            backgroundScope.launch { alice.hearAll(bob.localIceCandidates) }
            alice.createDataChannel("chat").orFail()
            alice.offerTo(bob)
            bob.answerTo(alice)
            TwoPeers.connected(alice)
            TwoPeers.connected(bob)
            assertTrue(currentTime < 5_000, "connected at $currentTime")
            assertEquals(2, lookups)
            assertIs<IceTrickle.Candidate>(told.single(), "the end of candidates waits for the server")
            // It comes when they have long settled: nobody asks it for a relay any more.
            testScheduler.advanceTimeBy(20_000)
            val server = addressOf("10.0.0.91", 3478)
            net.serve(backgroundScope, PayloadPeer(server.toPeerKey(), server.toPeerKey()), BufferFactory.Default, server)
            var asked = 0
            net.net.dropRule = VirtualDatagramNet.DropRule { _, to, _ -> (to == server.toPeerKey()).also { if (it) asked++ } }
            for (found in given) found(FoundServer.Turn(TurnServer(server, "user", "secret")))
            testScheduler.advanceTimeBy(5_000)
            assertEquals(0, asked)
            alice.close()
            bob.close()
            testScheduler.runCurrent()
            assertEquals(0, lookups)
        }

    @Test
    fun aGenerationWithoutCandidatesHasAnEndToo() =
        sessionTest {
            val pc = session(backgroundScope, testNet(), IceGatheringPolicy { GatherPlan(emptyList()) })
            val told = told(pc)
            pc.setLocalDescription().orFail()
            testScheduler.runCurrent()
            assertIs<IceTrickle.EndOfCandidates>(told.single())
        }

    @Test
    fun aCandidateForAnotherTransportIsReportedAndNotUsed() =
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, hostAt(ALICE, 4000))
            val bob = session(backgroundScope, net, hostAt(BOB, 5000))
            val dropped = ArrayList<SessionDiagnostic>()
            backgroundScope.launch { bob.diagnostics.collect { dropped += it } }
            val line = "candidate:1 1 udp 2130706431 $ALICE 4000 typ host"
            val early = IceTrickle.Candidate(line, MediaSection.ByIndex.of(1).orFail(), CandidateGeneration.Untagged)
            bob.addIceCandidate(early).orFail()
            bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
            alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()
            bob.addIceCandidate(IceTrickle.Candidate(line, MediaSection.ByMid(Mid("video")), CandidateGeneration.Untagged)).orFail()
            testScheduler.runCurrent()
            assertEquals<List<SessionDiagnostic>>(
                List(2) {
                    SessionDiagnostic.RemoteCandidateDiscarded(line, CandidateDiscardReason.OtherTransport)
                },
                dropped,
            )
            assertEquals(PeerConnectionState.Connecting, bob.connectionState.value)
            bob.addIceCandidate(IceTrickle.Candidate(line, MediaSection.ByMid(Mid("0")), CandidateGeneration.Untagged)).orFail()
            bob.addIceCandidate(IceTrickle.EndOfCandidates(CandidateGeneration.Untagged)).orFail()
            TwoPeers.connected(bob)
        }

    /** Two readers share them out, as with any channel; the second disturbs neither the first nor the application's scope. */
    @Test
    fun aSecondReaderHarmsNobody() =
        sessionTest {
            val app = CoroutineScope(coroutineContext + Job(coroutineContext.job)) // an ordinary one: whatever fails in it cancels it
            val pc = session(app, testNet(), GenerationalGathering(ALICE, 4000))
            val told = ArrayList<IceTrickle>()
            repeat(2) { app.launch { for (candidate in pc.localIceCandidates) told += candidate } }
            testScheduler.runCurrent()
            pc.setLocalDescription().orFail()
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
        sessionTest {
            val pc = session(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            pc.setLocalDescription().orFail()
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
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val pc = session(backgroundScope, p.net, GenerationalGathering("10.0.0.3", 6000))
            pc.createDataChannel().orFail()
            val offer = pc.setLocalDescription().orFail()
            p.bob.setRemoteDescription(offer).orFail()
            pc.setRemoteDescription(p.bob.setLocalDescription().orFail()).orFail()
            testScheduler.runCurrent()
            pc.restartIce()
            pc.setLocalDescription().orFail()
            testScheduler.runCurrent()
            pc.rollback().orFail()
            val first = CandidateGeneration.Tagged(Ufrag(ufragOf(offer.sdp)))
            assertEquals(first, assertIs<IceTrickle.Candidate>(pc.localIceCandidates.receive()).generation)
            assertEquals(IceTrickle.EndOfCandidates(first), pc.localIceCandidates.receive())
            assertTrue(pc.localIceCandidates.isEmpty)
        }
}

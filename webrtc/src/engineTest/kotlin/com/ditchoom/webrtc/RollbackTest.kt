package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A rollback undoes what the description it rolls back had done, and nothing else. */
class RollbackTest {
    @Test
    fun aFirstOfferRolledBackEndsWhatItBeganAndTheSessionIsNewAgain() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.alice.setLocalDescription(SdpType.Offer, p.alice.createOffer())
            testScheduler.runCurrent()
            assertEquals(listOf(4000), p.endsOf(ALICE))
            p.alice.setLocalDescription(SdpType.Rollback, "")
            assertEquals(emptyList(), p.endsOf(ALICE))
            assertEquals(PeerConnectionState.New, p.alice.connectionState.value)
            assertEquals(SignalingState.Stable, p.alice.signalingState.value)

            // She can still be the answerer.
            p.negotiate(from = p.bob, to = p.alice)
            TwoPeers.connected(p.alice)
            TwoPeers.connected(p.bob)
        }

    @Test
    fun aRemoteRestartOfferRolledBackLeavesTheGenerationAlone() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            val channel = p.connect()
            val before = p.bob.connectionState.value
            p.alice.restartIce()
            p.alice.offerTo(p.bob)
            testScheduler.runCurrent()
            p.bob.setRemoteDescription(SdpType.Rollback, "")
            p.alice.setLocalDescription(SdpType.Rollback, "")
            testScheduler.runCurrent()
            assertEquals(before, p.bob.connectionState.value)
            assertEquals(listOf(5000), p.endsOf(BOB))
            assertEquals(listOf(4000), p.endsOf(ALICE))
            assertEquals("after", TwoPeers.echo(channel, "after"))
            // Nothing of it is left over: the next round is a restart because alice still wants one, and moves both once.
            p.negotiate()
            assertEquals("again", TwoPeers.echo(channel, "again"))
            TwoPeers.connected(p.alice)
            TwoPeers.connected(p.bob)
            delay(1)
            assertEquals(1, p.endsOf(BOB).size)
            assertEquals(1, p.endsOf(ALICE).size)
        }

    /** The restart is agreed and has not nominated yet; the offer that is rolled back after it had nothing to do with it. */
    @Test
    fun anOrdinaryOfferRolledBackDoesNotTakeTheRestartBeforeItAlong() =
        runTest {
            val net = testNet()
            val late = CompletableDeferred<Unit>()
            var asked = 0
            val slowTheSecondTime =
                IceGatheringPolicy {
                    asked++
                    if (asked == 2) late.await()
                    GatherPlan(listOf(addressOf(ALICE, 3999 + asked)))
                }
            val p = TwoPeers(backgroundScope, net, slowTheSecondTime)
            val channel = p.connect()
            p.alice.restartIce()
            p.negotiate()
            testScheduler.runCurrent()
            assertIs<PeerConnectionState.Restarting>(p.alice.connectionState.value)

            p.alice.setLocalDescription(SdpType.Offer, p.alice.createOffer())
            p.alice.setLocalDescription(SdpType.Rollback, "")
            late.complete(Unit)
            TwoPeers.connected(p.alice)
            assertEquals("after", TwoPeers.echo(channel, "after"))
            assertEquals(listOf(4001), p.endsOf(ALICE))
        }

    @Test
    fun aRestartRolledBackAfterThePathWasLostIsFailedAgainAndTheRestartIsStillOwed() =
        runTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val channel = p.connect()
            net.takeDown(addressOf(BOB, 5000))
            val why = TwoPeers.failed(p.alice)
            p.alice.restartIce()
            p.alice.setLocalDescription(SdpType.Offer, p.alice.createOffer())
            testScheduler.runCurrent()
            assertEquals(PeerConnectionState.Connecting, p.alice.connectionState.value)
            p.alice.setLocalDescription(SdpType.Rollback, "")
            assertEquals(PeerConnectionState.Failed(why), p.alice.connectionState.value)
            delay(1)
            p.negotiate()
            TwoPeers.connected(p.alice)
            assertEquals("mended", TwoPeers.echo(channel, "mended"))
        }

    @Test
    fun aRollbackIsTheSameThroughEitherCall() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.alice.offerTo(p.bob)
            p.alice.setRemoteDescription(SdpType.Rollback, "")
            p.bob.setLocalDescription(SdpType.Rollback, "")
            assertEquals(SignalingState.Stable, p.alice.signalingState.value)
            assertEquals(SignalingState.Stable, p.bob.signalingState.value)
            testScheduler.runCurrent()
            assertTrue(p.net.openEnds.isEmpty())
            p.negotiate()
            TwoPeers.connected(p.alice)
        }

    @Test
    fun noCandidateOfARolledBackOfferIsToldAfterwards() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            pc.setLocalDescription(SdpType.Offer, pc.createOffer())
            testScheduler.runCurrent() // gathered, and nobody has read it yet
            pc.setLocalDescription(SdpType.Rollback, "")
            val offer = pc.createOffer()
            pc.setLocalDescription(SdpType.Offer, offer)
            val told = ArrayList<String>()
            backgroundScope.launchCollect(pc, told)
            testScheduler.runCurrent()
            assertEquals(1, told.size, "$told")
            assertTrue("ufrag ${ufragOf(offer)}" in told.single(), told.single())
        }

    /** A browser's certificate is the connection's too. So a peer whose answer never came back can still be reached by the next offer. */
    @Test
    fun theCertificateOutlivesARollbackAndAPeerThatHasAnsweredInVainIsReached() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            val first = p.alice.offerTo(p.bob)
            p.bob.setLocalDescription(SdpType.Answer, p.bob.createAnswer()) // lost on the way
            testScheduler.runCurrent()
            p.alice.setLocalDescription(SdpType.Rollback, "")
            val second = p.alice.offerTo(p.bob)
            for (same in listOf("a=fingerprint:", "a=tls-id:")) assertEquals(valueOf(first, same), valueOf(second, same))
            assertNotEquals(ufragOf(first), ufragOf(second))
            p.bob.answerTo(p.alice)
            TwoPeers.connected(p.alice)
            TwoPeers.connected(p.bob)
        }
}

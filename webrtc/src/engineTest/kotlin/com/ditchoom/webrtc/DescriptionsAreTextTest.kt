package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** RFC 9429 section 4.1.8 and 4.1.9: createOffer and createAnswer write a description. Only applying one changes the session. */
class DescriptionsAreTextTest {
    private class AskedPolicy(
        private val inner: IceGatheringPolicy,
    ) : IceGatheringPolicy {
        var asked = 0

        override suspend fun plan(): GatherPlan {
            asked++
            return inner.plan()
        }
    }

    @Test
    fun anOfferOpensNothingAndGathersOnlyOnceItIsApplied() =
        runTest {
            val net = testNet()
            val plans = AskedPolicy(GenerationalGathering(ALICE, 4000))
            val p = TwoPeers(backgroundScope, net, plans)
            repeat(3) { p.alice.createOffer() }
            testScheduler.runCurrent()
            assertEquals(0, plans.asked)
            assertEquals(emptyList(), net.everOpened)
            assertEquals(emptyList(), p.toldByAlice)
            assertEquals(PeerConnectionState.New, p.alice.connectionState.value)
            assertEquals(SignalingState.Stable, p.alice.signalingState.value)

            p.alice.setLocalDescription(SdpType.Offer, p.alice.createOffer())
            testScheduler.runCurrent()
            assertEquals(1, plans.asked)
            assertEquals(listOf(4000), p.endsOf(ALICE))
            assertEquals(1, p.toldByAlice.size)
        }

    @Test
    fun aRemoteOfferAndAnUnusedAnswerStartNothing() =
        runTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            p.alice.offerTo(p.bob)
            p.bob.createAnswer()
            testScheduler.runCurrent()
            assertEquals(emptyList(), p.endsOf(BOB))
            assertEquals(PeerConnectionState.New, p.bob.connectionState.value)
            p.bob.answerTo(p.alice)
            TwoPeers.connected(p.bob)
        }

    @Test
    fun aRestartOfferThatIsThrownAwayLeavesTheSessionAsItWas() =
        runTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val channel = p.connect()
            val before = p.alice.connectionState.value
            val opened = net.everOpened.size

            p.alice.restartIce()
            val offer = p.alice.createOffer()
            testScheduler.runCurrent()
            assertEquals(before, p.alice.connectionState.value)
            assertEquals(opened, net.everOpened.size)
            assertEquals("still", TwoPeers.echo(channel, "still"))

            // The restart is still owed, and any of the texts can carry it.
            p.alice.createOffer()
            p.alice.setLocalDescription(SdpType.Offer, offer)
            p.bob.setRemoteDescription(SdpType.Offer, offer)
            p.bob.answerTo(p.alice)
            p.alice.connectionState.let { TwoPeers.connected(p.alice) }
            assertEquals("after", TwoPeers.echo(channel, "after"))
            assertEquals(listOf(4001), p.endsOf(ALICE))
        }

    @Test
    fun anAnswerToARestartOfferThatIsThrownAwayPinsAndSwapsNothing() =
        runTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val channel = p.connect()
            p.alice.restartIce()
            p.alice.offerTo(p.bob)
            val answer = p.bob.createAnswer()
            testScheduler.runCurrent()
            assertEquals(listOf(5000), p.endsOf(BOB))
            assertNotEquals("", ufragOf(answer))
            assertEquals("during", TwoPeers.echo(channel, "during"))
        }

    @Test
    fun textThatNamesCredentialsThisSessionDidNotMakeIsRefusedAndChangesNothing() =
        runTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val foreign = p.bob.createOffer()
            assertFailsWith<JsepStateException> { p.alice.setLocalDescription(SdpType.Offer, foreign) }
            testScheduler.runCurrent()
            assertEquals(SignalingState.Stable, p.alice.signalingState.value)
            assertEquals(emptyList(), net.everOpened)
            val channel = p.connect()
            assertEquals("fine", TwoPeers.echo(channel, "fine"))
        }
}

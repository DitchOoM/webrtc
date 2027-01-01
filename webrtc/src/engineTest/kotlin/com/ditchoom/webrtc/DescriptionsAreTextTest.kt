package com.ditchoom.webrtc

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
        sessionTest {
            val net = testNet()
            val plans = AskedPolicy(GenerationalGathering(ALICE, 4000))
            val p = TwoPeers(backgroundScope, net, plans)
            repeat(3) {
                p.alice
                    .createOffer()
                    .orFail()
                    .sdp
            }
            testScheduler.runCurrent()
            assertEquals(0, plans.asked)
            assertEquals(emptyList(), net.everOpened)
            assertEquals(emptyList(), p.toldByAlice)
            assertEquals(PeerConnectionState.New, p.alice.connectionState.value)
            assertEquals(SignalingState.Stable, p.alice.negotiation.value.state)

            p.alice
                .setLocalDescription(
                    SdpType.Offer,
                    p.alice
                        .createOffer()
                        .orFail()
                        .sdp,
                ).orFail()
            testScheduler.runCurrent()
            assertEquals(1, plans.asked)
            assertEquals(listOf(4000), p.endsOf(ALICE))
            assertEquals(1, p.toldByAlice.size)
        }

    @Test
    fun aRemoteOfferAndAnUnusedAnswerStartNothing() =
        sessionTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            p.alice.offerTo(p.bob)
            p.bob
                .createAnswer()
                .orFail()
                .sdp
            testScheduler.runCurrent()
            assertEquals(emptyList(), p.endsOf(BOB))
            assertEquals(PeerConnectionState.New, p.bob.connectionState.value)
            p.bob.answerTo(p.alice)
            TwoPeers.connected(p.bob)
        }

    @Test
    fun aRestartOfferThatIsThrownAwayLeavesTheSessionAsItWas() =
        sessionTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val channel = p.connect()
            val before = p.alice.connectionState.value
            val opened = net.everOpened.size

            p.alice.restartIce()
            val offer =
                p.alice
                    .createOffer()
                    .orFail()
                    .sdp
            testScheduler.runCurrent()
            assertEquals(before, p.alice.connectionState.value)
            assertEquals(opened, net.everOpened.size)
            assertEquals("still", TwoPeers.echo(channel, "still"))

            // The restart is still owed, and the last text written can carry it, no older one (W3C, setLocalDescription).
            val last =
                p.alice
                    .createOffer()
                    .orFail()
                    .sdp
            val error = wrongStateOf { p.alice.setLocalDescription(SdpType.Offer, offer) }
            assertEquals(JsepError.NotOurDescription, error)
            p.alice.setLocalDescription(SdpType.Offer, last).orFail()
            p.bob.setRemoteDescription(SdpType.Offer, last).orFail()
            p.bob.answerTo(p.alice)
            p.alice.connectionState.let { TwoPeers.connected(p.alice) }
            assertEquals("after", TwoPeers.echo(channel, "after"))
            delay(3_001) // the ends before are kept for what is still on its way to them
            assertEquals(listOf(4001), p.endsOf(ALICE))
        }

    @Test
    fun anAnswerToARestartOfferThatIsThrownAwayPinsAndSwapsNothing() =
        sessionTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val channel = p.connect()
            p.alice.restartIce()
            p.alice.offerTo(p.bob)
            val answer =
                p.bob
                    .createAnswer()
                    .orFail()
                    .sdp
            testScheduler.runCurrent()
            assertEquals(listOf(5000), p.endsOf(BOB))
            assertNotEquals("", ufragOf(answer))
            assertEquals("during", TwoPeers.echo(channel, "during"))
        }

    /** `setLocalDescription` without a text writes what the state asks for, applies it and returns it. */
    @Test
    fun theStateSaysWhichDescriptionIsWritten() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val offer = assertIs<Description.Offer>(p.alice.setLocalDescription().orFail())
            assertIs<Description.Offer>(p.alice.setLocalDescription().orFail()) // replaces it, with the same credentials
            p.bob.setRemoteDescription(offer).orFail()
            val answer = assertIs<Description.Answer>(p.bob.setLocalDescription().orFail())
            p.alice.setRemoteDescription(answer).orFail()
            TwoPeers.connected(p.alice)
            TwoPeers.connected(p.bob)
        }

    @Test
    fun whereThereIsNothingToOfferOrToAnswerItSaysSo() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.bob.setRemoteDescription(p.alice.setLocalDescription().orFail()).orFail()
            p.alice
                .setRemoteDescription(
                    p.bob
                        .createAnswer()
                        .orFail()
                        .provisional(),
                ).orFail()
            val error = wrongStateOf { p.alice.setLocalDescription() }
            assertEquals(SignalingState.HaveRemotePrAnswer, assertIs<JsepError.InvalidTransition>(error).from)
            p.alice.close()
            assertEquals<Failure>(Ended(ConnectionEnd.Closed(Side.Here)), failureOf { p.alice.setLocalDescription() })
        }

    /** A text that cannot come now is refused for that, and nobody looks into it (RFC 9429 sections 5.5 and 5.6). */
    @Test
    fun theStateIsCheckedBeforeTheText() =
        sessionTest {
            val pc = session(backgroundScope, testNet(), hostAt(ALICE, 4000))
            for (call in listOf<
                suspend (
                    Description,
                ) -> Outcome<*, Failure>,
            >({ pc.setLocalDescription(it) }, { pc.setRemoteDescription(it) })) {
                assertEquals(SignalingState.Stable, refusingStateOf { call(Description.Answer("no sdp")) })
            }
        }

    @Test
    fun textThatNamesCredentialsThisSessionDidNotMakeIsRefusedAndChangesNothing() =
        sessionTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val foreign =
                p.bob
                    .createOffer()
                    .orFail()
                    .sdp
            wrongStateOf { p.alice.setLocalDescription(SdpType.Offer, foreign) }
            testScheduler.runCurrent()
            assertEquals(SignalingState.Stable, p.alice.negotiation.value.state)
            assertEquals(emptyList(), net.everOpened)
            val channel = p.connect()
            assertEquals("fine", TwoPeers.echo(channel, "fine"))
        }
}

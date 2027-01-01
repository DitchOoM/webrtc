package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SetupRole
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Answers that are no answer to the offer there is, and offers that take another one's place. */
class AnswersThatDoNotFitTest {
    /** RFC 8842 section 5.3: an answer is active or passive. */
    @Test
    fun anAnswerThatNamesNoRoleIsRefusedAndTheOfferStands() =
        sessionTest {
            for (setup in listOf(SetupRole.ActPass, SetupRole.HoldConn)) {
                val p = TwoPeers(backgroundScope, testNet())
                p.alice.offerTo(p.bob)
                val answer =
                    p.bob
                        .createAnswer()
                        .orFail()
                        .sdp
                p.bob.setLocalDescription(SdpType.Answer, answer).orFail()
                val open = answer.replace("a=setup:active", "a=setup:${setup.token}")
                val error = unusableOf { p.alice.setRemoteDescription(SdpType.Answer, open) }
                assertEquals(SdpRejectReason.SetupNotAnswered(setup), error)
                assertEquals(SignalingState.HaveLocalOffer, p.alice.negotiation.value.state)
                p.alice.setRemoteDescription(SdpType.Answer, answer).orFail()
                TwoPeers.connected(p.alice)
                p.alice.close()
                p.bob.close()
            }
        }

    /** RFC 9429 section 5.10: an offer that restarts ICE is answered by a restart. */
    @Test
    fun anAnswerWithTheOldCredentialsDoesNotAnswerARestart() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val channel = p.connect()
            val old =
                credentialsOf(
                    p.bob
                        .createOffer()
                        .orFail()
                        .sdp,
                )
            p.alice.restartIce()
            p.alice.offerTo(p.bob)
            val answer =
                p.bob
                    .createAnswer()
                    .orFail()
                    .sdp
            p.bob.setLocalDescription(SdpType.Answer, answer).orFail()
            val stale = answer.withCredentials(old)
            val error = unusableOf { p.alice.setRemoteDescription(SdpType.Answer, stale) }
            assertEquals(SdpRejectReason.IceRestartNotAnswered, error)
            assertEquals(SignalingState.HaveLocalOffer, p.alice.negotiation.value.state)
            p.alice.setRemoteDescription(SdpType.Answer, answer).orFail()
            TwoPeers.connected(p.alice)
            assertEquals("after", TwoPeers.echo(channel, "after"))
        }

    /** The same section: only the offer decides that ICE restarts. */
    @Test
    fun anAnswerWithNewCredentialsToAnOfferWithoutARestartIsRefused() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val channel = p.connect()
            val before = p.alice.connectionState.value
            p.alice.offerTo(p.bob)
            val answer =
                p.bob
                    .createAnswer()
                    .orFail()
                    .sdp
            p.bob.setLocalDescription(SdpType.Answer, answer).orFail()
            val (ufrag, password) = credentialsOf(answer)
            for (changed in listOf("wxyz" to password, ufrag to OTHER_PASSWORD, "wxyz" to OTHER_PASSWORD)) {
                val other = answer.withCredentials(changed)
                val error = unusableOf { p.alice.setRemoteDescription(SdpType.Answer, other) }
                assertEquals(SdpRejectReason.IceRestartNotOffered, error)
            }
            assertEquals(SignalingState.HaveLocalOffer, p.alice.negotiation.value.state)
            p.alice.setRemoteDescription(SdpType.Answer, answer).orFail()
            assertEquals(before, p.alice.connectionState.value)
            assertEquals("after", TwoPeers.echo(channel, "after"))
        }

    /** RFC 9429 section 5.10: an offer restarts ICE when the ufrag or the password has changed; one of them is enough. */
    @Test
    fun anOfferThatChangesOneOfTheTwoIsARestart() =
        sessionTest {
            for (which in 0..1) {
                val p = TwoPeers(backgroundScope, testNet())
                p.connect()
                val his =
                    ufragOf(
                        p.bob
                            .createOffer()
                            .orFail()
                            .sdp,
                    )
                val offer =
                    p.alice
                        .createOffer()
                        .orFail()
                        .sdp
                val (ufrag, password) = credentialsOf(offer)
                p.bob
                    .setRemoteDescription(
                        SdpType.Offer,
                        offer.withCredentials(if (which == 0) "wxyz" to password else ufrag to OTHER_PASSWORD),
                    ).orFail()
                assertNotEquals(
                    his,
                    ufragOf(
                        p.bob
                            .createAnswer()
                            .orFail()
                            .sdp,
                    ),
                )
                p.alice.close()
                p.bob.close()
            }
        }

    /** An offer in have-local-offer replaces the one before it; the state is the same before and after, and so it is in between. */
    @Test
    fun anOfferThatReplacesOursIsNoDetourThroughStable() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val signalling = ArrayList<SignalingState>()
            val connection = ArrayList<PeerConnectionState>()
            backgroundScope.launch {
                p.alice.negotiation
                    .map { it.state }
                    .distinctUntilChanged()
                    .collect { signalling += it }
            }
            backgroundScope.launch { p.alice.connectionState.collect { connection += it } }
            testScheduler.runCurrent()
            p.alice
                .setLocalDescription(
                    SdpType.Offer,
                    p.alice
                        .createOffer()
                        .orFail()
                        .sdp,
                ).orFail()
            testScheduler.runCurrent()
            p.alice.restartIce()
            p.alice.offerTo(p.bob)
            testScheduler.runCurrent()
            assertEquals(listOf(SignalingState.Stable, SignalingState.HaveLocalOffer), signalling)
            assertEquals(listOf(PeerConnectionState.New, PeerConnectionState.Connecting), connection)
            p.bob.answerTo(p.alice)
            TwoPeers.connected(p.alice)
        }

    /** When the one that replaces ours cannot begin, ours is gone all the same, and the state says so. */
    @Test
    fun anOfferThatCannotReplaceOursLeavesNoOffer() =
        sessionTest {
            val net = testNet()
            val limited = Limited(net)
            val alice = session(backgroundScope, limited, GenerationalGathering(ALICE, 4000))
            alice.setLocalDescription(SdpType.Offer, alice.createOffer().orFail().sdp).orFail()
            testScheduler.runCurrent()
            alice.restartIce()
            val second = alice.createOffer().orFail().sdp
            assertFailsWith<NoNetwork> { alice.setLocalDescription(SdpType.Offer, second).orFail() }
            assertEquals(SignalingState.Stable, alice.negotiation.value.state)
            assertEquals(PeerConnectionState.New, alice.connectionState.value)
            assertTrue(net.openEnds.isEmpty())
            limited.left = 1
            val p = TwoPeers(backgroundScope, net, alice, session(backgroundScope, net, hostAt(BOB, 5000)))
            p.negotiate()
            TwoPeers.connected(alice)
        }

    private class NoNetwork : Exception("no network now")

    /** Can be entered [left] times more. */
    private class Limited(
        private val net: VirtualIceNetwork,
    ) : IceNetwork {
        var left = 1

        override fun enter(): LoopNetwork = if (left-- > 0) net.enter() else throw NoNetwork()
    }

    private fun credentialsOf(sdp: String): Pair<String, String> = ufragOf(sdp) to valueOf(sdp, "a=ice-pwd:")

    private fun String.withCredentials(to: Pair<String, String>): String =
        replace("a=ice-ufrag:" + ufragOf(this), "a=ice-ufrag:" + to.first)
            .replace("a=ice-pwd:" + valueOf(this, "a=ice-pwd:"), "a=ice-pwd:" + to.second)

    private companion object {
        const val OTHER_PASSWORD = "abcdefghijklmnopqrstuvwx"
    }
}

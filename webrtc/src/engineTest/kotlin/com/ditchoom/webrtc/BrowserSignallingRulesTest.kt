package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Every cell of [SignallingCall] and every [ContentRule], held against this library one by one. */
class BrowserSignallingRulesTest {
    private val states =
        listOf(
            SignalingState.Stable,
            SignalingState.HaveLocalOffer,
            SignalingState.HaveRemoteOffer,
            SignalingState.HaveLocalPrAnswer,
            SignalingState.HaveRemotePrAnswer,
            SignalingState.Closed,
        )

    /** A connection in [state], and a peer whose texts fit it. */
    private class At(
        val pc: NativePeerConnection,
        val peer: NativePeerConnection,
    )

    private suspend fun TestScope.at(state: SignalingState): At {
        val net = testNet()
        val pc = NativePeerConnection(backgroundScope, net, GenerationalGathering(ALICE, 4000))
        val peer = NativePeerConnection(backgroundScope, net, GenerationalGathering(BOB, 5000))
        when (state) {
            SignalingState.Stable -> Unit
            SignalingState.HaveLocalOffer -> pc.setLocalDescription()
            SignalingState.HaveRemoteOffer -> pc.setRemoteDescription(peer.setLocalDescription())
            SignalingState.HaveLocalPrAnswer -> {
                pc.setRemoteDescription(peer.setLocalDescription())
                pc.setLocalDescription(pc.createAnswer().provisional())
            }
            SignalingState.HaveRemotePrAnswer -> {
                peer.setRemoteDescription(pc.setLocalDescription())
                pc.setRemoteDescription(peer.createAnswer().provisional())
            }
            SignalingState.Closed -> pc.close()
        }
        assertEquals(state, pc.signalingState.value)
        return At(pc, peer)
    }

    /** The peer's answer to the offer that waits here, or, where none waits, one to an offer of nobody's. */
    private suspend fun At.theirAnswer(): Description.Answer {
        val offer =
            when (val n = pc.negotiation.value) {
                is Negotiation.HaveLocalOffer -> n.offer
                is Negotiation.HaveRemotePrAnswer -> n.offer
                else -> return Description.Answer("")
            }
        if (peer.signalingState.value != SignalingState.HaveRemoteOffer) peer.setRemoteDescription(offer)
        return peer.createAnswer()
    }

    private suspend fun At.theirOffer(): Description.Offer {
        if (peer.signalingState.value in listOf(SignalingState.HaveRemoteOffer, SignalingState.HaveLocalOffer)) peer.rollback()
        return peer.createOffer()
    }

    private suspend fun At.make(call: SignallingCall) {
        when (call) {
            SignallingCall.CreateOffer -> pc.createOffer()
            SignallingCall.CreateAnswer -> pc.createAnswer()
            SignallingCall.SetLocalByState -> pc.setLocalDescription()
            SignallingCall.SetLocalOffer -> pc.setLocalDescription(written(Description.Offer("")) { createOffer() })
            SignallingCall.SetLocalPrAnswer ->
                pc.setLocalDescription(written(Description.ProvisionalAnswer("")) { createAnswer().provisional() })
            SignallingCall.SetLocalAnswer -> pc.setLocalDescription(written(Description.Answer("")) { createAnswer() })
            SignallingCall.SetLocalRollback, SignallingCall.SetRemoteRollback -> pc.rollback()
            SignallingCall.SetRemoteOffer -> pc.setRemoteDescription(theirOffer())
            SignallingCall.SetRemotePrAnswer -> pc.setRemoteDescription(theirAnswer().provisional())
            SignallingCall.SetRemoteAnswer -> pc.setRemoteDescription(theirAnswer())
            SignallingCall.AddIceCandidate -> pc.addIceCandidate(IceTrickle.EndOfCandidates(CandidateGeneration.Untagged))
            SignallingCall.RestartIce -> pc.restartIce()
            SignallingCall.CreateDataChannel -> pc.createDataChannel()
            SignallingCall.Close -> pc.close()
        }
    }

    /** A text of its own where it can write one; elsewhere it is the state that has to refuse [other]. */
    private suspend fun At.written(
        other: Description,
        write: suspend NativePeerConnection.() -> Description,
    ): Description =
        try {
            pc.write()
        } catch (_: IllegalStateException) {
            other
        }

    @Test
    fun everyCellOfTheTable() =
        runTest {
            for (call in SignallingCall.entries) {
                for (state in states) {
                    val what = "$call in $state"
                    val at = at(state)
                    when (val outcome = call.outcomeIn(state)) {
                        is SignallingOutcome.Accepted -> {
                            at.make(call)
                            assertEquals(outcome.state, at.pc.signalingState.value, what)
                            assertEquals(outcome.state, at.pc.negotiation.value.state, what)
                        }
                        SignallingOutcome.InvalidState -> {
                            val before = at.pc.negotiation.value
                            val error = assertFailsWith<IllegalStateException>(what) { at.make(call) }
                            if (state == SignalingState.Closed) {
                                assertIs<PeerConnectionClosedException>(error, what)
                            } else {
                                assertEquals(
                                    state,
                                    assertIs<JsepError.InvalidTransition>(assertIs<JsepStateException>(error).error).from,
                                    what,
                                )
                            }
                            assertEquals(before, at.pc.negotiation.value, "$what changes nothing")
                        }
                    }
                    at.pc.close()
                    at.peer.close()
                }
            }
        }

    private fun String.with(
        attribute: String,
        value: String,
    ) = replace("a=$attribute:" + valueOf(this, "a=$attribute:"), "a=$attribute:$value")

    @Test
    fun everyRuleOnTheContent() =
        runTest {
            for (rule in ContentRule.entries) {
                val net = testNet()
                val p = TwoPeers(backgroundScope, net)
                p.connect()
                val settled = (p.alice.negotiation.value as Negotiation.Stable).settled as Negotiation.Settled.Exchange
                val call: suspend () -> Unit =
                    when (rule) {
                        ContentRule.LocalOfferChanged -> {
                            val offer = Description.Offer(p.alice.createOffer().sdp + "a=x-more:1\r\n")
                            suspend { p.alice.setLocalDescription(offer) }
                        }
                        ContentRule.LocalOfferNotTheLastOne -> {
                            val offer = p.alice.createOffer()
                            p.alice.createOffer()
                            suspend { p.alice.setLocalDescription(offer) }
                        }
                        ContentRule.LocalAnswerChanged -> {
                            p.alice.setRemoteDescription(p.bob.setLocalDescription())
                            val answer = Description.Answer(p.alice.createAnswer().sdp + "a=x-more:1\r\n")
                            suspend { p.alice.setLocalDescription(answer) }
                        }
                        ContentRule.RemoteTextIsNoSdp -> suspend { p.alice.setRemoteDescription(Description.Offer("no sdp")) }
                        ContentRule.RemoteWithoutCredentials -> {
                            val offer = p.bob.createOffer().sdp
                            val without = offer.lines().filterNot { it.startsWith("a=ice-ufrag:") }.joinToString("\r\n")
                            suspend { p.alice.setRemoteDescription(Description.Offer(without)) }
                        }
                        ContentRule.AnswerLeavesTheRoleOpen -> {
                            p.bob.setRemoteDescription(p.alice.setLocalDescription())
                            val answer =
                                p.bob
                                    .createAnswer()
                                    .sdp
                                    .with("setup", "actpass")
                            suspend { p.alice.setRemoteDescription(Description.Answer(answer)) }
                        }
                        ContentRule.AnswerDoesNotRestart -> {
                            p.alice.restartIce()
                            p.alice.setLocalDescription()
                            suspend { p.alice.setRemoteDescription(settled.remote) }
                        }
                        ContentRule.AnswerRestartsByItself -> {
                            p.bob.setRemoteDescription(p.alice.setLocalDescription())
                            val answer =
                                p.bob
                                    .createAnswer()
                                    .sdp
                                    .with("ice-ufrag", "wxyz")
                            suspend { p.alice.setRemoteDescription(Description.Answer(answer)) }
                        }
                    }
                val before = p.alice.negotiation.value to p.alice.connectionState.value
                when (rule.outcome) {
                    ContentOutcome.InvalidModification ->
                        assertEquals(JsepError.NotOurDescription, assertFailsWith<JsepStateException>("$rule") { call() }.error)
                    ContentOutcome.Refused -> assertFailsWith<SdpFormatException>("$rule") { call() }
                }
                assertEquals(before, p.alice.negotiation.value to p.alice.connectionState.value, "$rule changes nothing")
                p.alice.close()
                p.bob.close()
            }
        }
}

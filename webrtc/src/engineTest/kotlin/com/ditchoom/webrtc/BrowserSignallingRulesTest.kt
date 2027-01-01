package com.ditchoom.webrtc

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals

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
        val pc = session(backgroundScope, net, GenerationalGathering(ALICE, 4000))
        val peer = session(backgroundScope, net, GenerationalGathering(BOB, 5000))
        when (state) {
            SignalingState.Stable -> Unit
            SignalingState.HaveLocalOffer -> pc.setLocalDescription().orFail()
            SignalingState.HaveRemoteOffer -> pc.setRemoteDescription(peer.setLocalDescription().orFail()).orFail()
            SignalingState.HaveLocalPrAnswer -> {
                pc.setRemoteDescription(peer.setLocalDescription().orFail()).orFail()
                pc.setLocalDescription(pc.createAnswer().orFail().provisional()).orFail()
            }
            SignalingState.HaveRemotePrAnswer -> {
                peer.setRemoteDescription(pc.setLocalDescription().orFail()).orFail()
                pc.setRemoteDescription(peer.createAnswer().orFail().provisional()).orFail()
            }
            SignalingState.Closed -> pc.close()
        }
        assertEquals(state, pc.negotiation.value.state)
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
        if (peer.negotiation.value.state != SignalingState.HaveRemoteOffer) peer.setRemoteDescription(offer).orFail()
        return peer.createAnswer().orFail()
    }

    private suspend fun At.theirOffer(): Description.Offer {
        if (peer.negotiation.value.state in listOf(SignalingState.HaveRemoteOffer, SignalingState.HaveLocalOffer)) peer.rollback().orFail()
        return peer.createOffer().orFail()
    }

    private suspend fun At.make(call: SignallingCall): Outcome<*, Failure> =
        when (call) {
            SignallingCall.CreateOffer -> pc.createOffer()
            SignallingCall.CreateAnswer -> pc.createAnswer()
            SignallingCall.SetLocalByState -> pc.setLocalDescription()
            SignallingCall.SetLocalOffer -> pc.setLocalDescription(written(Description.Offer("")) { createOffer() })
            SignallingCall.SetLocalPrAnswer ->
                pc.setLocalDescription(
                    written(Description.ProvisionalAnswer("")) {
                        createAnswer().fold<Outcome<Description, Failure>>({ Outcome.ok(it.provisional()) }, { Outcome.failed(it) })
                    },
                )
            SignallingCall.SetLocalAnswer -> pc.setLocalDescription(written(Description.Answer("")) { createAnswer() })
            SignallingCall.SetLocalRollback, SignallingCall.SetRemoteRollback -> pc.rollback()
            SignallingCall.SetRemoteOffer -> pc.setRemoteDescription(theirOffer())
            SignallingCall.SetRemotePrAnswer -> pc.setRemoteDescription(theirAnswer().provisional())
            SignallingCall.SetRemoteAnswer -> pc.setRemoteDescription(theirAnswer())
            SignallingCall.AddIceCandidate -> pc.addIceCandidate(IceTrickle.EndOfCandidates(CandidateGeneration.Untagged))
            SignallingCall.RestartIce -> pc.restartIce().let { Outcome.Ok }
            SignallingCall.CreateDataChannel -> pc.createDataChannel()
            SignallingCall.Close -> pc.close().let { Outcome.Ok }
        }

    /** A text of its own where it can write one; elsewhere it is the state that has to refuse [other]. */
    private suspend fun At.written(
        other: Description,
        write: suspend NativePeerConnection.() -> Outcome<Description, Failure>,
    ): Description = pc.write().getOrElse { other }

    @Test
    fun everyCellOfTheTable() =
        sessionTest {
            for (call in SignallingCall.entries) {
                for (state in states) {
                    val what = "$call in $state"
                    val at = at(state)
                    when (val outcome = call.outcomeIn(state)) {
                        is SignallingOutcome.Accepted -> {
                            at.make(call).orFail()
                            assertEquals(outcome.state, at.pc.negotiation.value.state, what)
                        }
                        SignallingOutcome.InvalidState -> {
                            val before = at.pc.negotiation.value
                            if (state == SignalingState.Closed) {
                                assertEquals<Failure>(Ended(ConnectionEnd.Closed(Side.Here)), failureOf(what) { at.make(call) }, what)
                            } else {
                                assertEquals(state, refusingStateOf(what) { at.make(call) }, what)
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
        sessionTest {
            for (rule in ContentRule.entries) {
                val net = testNet()
                val p = TwoPeers(backgroundScope, net)
                p.connect()
                val settled = (p.alice.negotiation.value as Negotiation.Stable).settled as Negotiation.Settled.Exchange
                val call: suspend () -> Outcome<*, Failure> =
                    when (rule) {
                        ContentRule.LocalOfferChanged -> {
                            val offer =
                                Description.Offer(
                                    p.alice
                                        .createOffer()
                                        .orFail()
                                        .sdp + "a=x-more:1\r\n",
                                )
                            suspend { p.alice.setLocalDescription(offer) }
                        }
                        ContentRule.LocalOfferNotTheLastOne -> {
                            val offer = p.alice.createOffer().orFail()
                            p.alice.createOffer().orFail()
                            suspend { p.alice.setLocalDescription(offer) }
                        }
                        ContentRule.LocalAnswerChanged -> {
                            p.alice.setRemoteDescription(p.bob.setLocalDescription().orFail()).orFail()
                            val answer =
                                Description.Answer(
                                    p.alice
                                        .createAnswer()
                                        .orFail()
                                        .sdp + "a=x-more:1\r\n",
                                )
                            suspend { p.alice.setLocalDescription(answer) }
                        }
                        ContentRule.RemoteTextIsNoSdp -> suspend { p.alice.setRemoteDescription(Description.Offer("no sdp")) }
                        ContentRule.RemoteWithoutCredentials -> {
                            val offer =
                                p.bob
                                    .createOffer()
                                    .orFail()
                                    .sdp
                            val without = offer.lines().filterNot { it.startsWith("a=ice-ufrag:") }.joinToString("\r\n")
                            suspend { p.alice.setRemoteDescription(Description.Offer(without)) }
                        }
                        ContentRule.AnswerLeavesTheRoleOpen -> {
                            p.bob.setRemoteDescription(p.alice.setLocalDescription().orFail()).orFail()
                            val answer =
                                p.bob
                                    .createAnswer()
                                    .orFail()
                                    .sdp
                                    .with("setup", "actpass")
                            suspend { p.alice.setRemoteDescription(Description.Answer(answer)) }
                        }
                        ContentRule.AnswerDoesNotRestart -> {
                            p.alice.restartIce()
                            p.alice.setLocalDescription().orFail()
                            suspend { p.alice.setRemoteDescription(settled.remote) }
                        }
                        ContentRule.AnswerRestartsByItself -> {
                            p.bob.setRemoteDescription(p.alice.setLocalDescription().orFail()).orFail()
                            val answer =
                                p.bob
                                    .createAnswer()
                                    .orFail()
                                    .sdp
                                    .with("ice-ufrag", "wxyz")
                            suspend { p.alice.setRemoteDescription(Description.Answer(answer)) }
                        }
                    }
                val before = p.alice.negotiation.value to p.alice.connectionState.value
                when (rule.outcome) {
                    ContentOutcome.InvalidModification ->
                        assertEquals(JsepError.NotOurDescription, wrongStateOf("$rule") { call() })
                    ContentOutcome.Refused -> unusableOf("$rule") { call() }
                }
                assertEquals(before, p.alice.negotiation.value to p.alice.connectionState.value, "$rule changes nothing")
                p.alice.close()
                p.bob.close()
            }
        }
}

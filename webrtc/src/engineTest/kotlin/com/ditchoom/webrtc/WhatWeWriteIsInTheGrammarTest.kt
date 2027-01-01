package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Everything a session gives the application for its peer, with every kind of candidate and in every exchange there is, against [SdpGrammar]. The
 * helpers of the other tests hold what they carry against it as well ([inTheGrammar]).
 */
class WhatWeWriteIsInTheGrammarTest {
    private val stun = addressOf("10.0.0.90", 3478)
    private val turn = addressOf("10.0.0.91", 3478)
    private val relays = (0..7).map { addressOf("10.0.0.91", 50_000 + it) }

    private fun TestScope.net(): VirtualIceNetwork {
        val net = testNet()
        val factory = BufferFactory.Default
        net.serve(backgroundScope, StunServerMachine(), factory, stun)
        val server = TurnServerMachine(turn.toPeerKey(), relays.map { it.toPeerKey() }, factory, mapOf("alice" to "secret"))
        net.serve(backgroundScope, server, factory, turn, *relays.toTypedArray())
        return net
    }

    private fun VirtualIceNetwork.on(
        scope: CoroutineScope,
        hosts: List<String>,
        names: HostNames,
        offer: CandidateOffer,
    ): WebRtc {
        var port = 4000
        val plan =
            IceGatheringPolicy {
                GatherPlan(hosts.map { addressOf(it, port++) }, listOf(stun), listOf(TurnServer(turn, "alice", "secret")), offer)
            }
        return webRtcIn(hostAt(*hosts.map { addressOf(it, 0).ip }.toTypedArray()), scope, { _, _, _ -> plan }) {
            ownStack {
                hostNames =
                    names
            }
        }
    }

    @Test
    fun everyDescriptionAndEveryCandidate() {
        for (names in listOf(HostNames.ResolvedOnly, HostNames.Published)) {
            for (offer in listOf(CandidateOffer.All, CandidateOffer.RelayedOnly)) {
                val told = HashSet<String>()
                val texts = ArrayList<String>()
                sessionTest {
                    val net = net()
                    val alice = net.on(backgroundScope, listOf(ALICE, "fd00::1"), names, offer).peerConnection().orFail()
                    val bob = net.on(backgroundScope, listOf(BOB, "fd00::2"), names, CandidateOffer.All).peerConnection().orFail()
                    for ((from, to) in listOf(alice to bob, bob to alice)) {
                        backgroundScope.launch {
                            for (candidate in from.localIceCandidates) {
                                told += candidate.inTheGrammar().toInit().candidate
                                to.addIceCandidate(candidate).orFail()
                            }
                        }
                    }

                    suspend fun exchange(
                        from: PeerConnection,
                        to: PeerConnection,
                    ) {
                        to
                            .setRemoteDescription(
                                from
                                    .setLocalDescription()
                                    .orFail()
                                    .inTheGrammar()
                                    .also { texts += it.sdp },
                            ).orFail()
                        from
                            .setRemoteDescription(
                                to
                                    .setLocalDescription()
                                    .orFail()
                                    .inTheGrammar()
                                    .also { texts += it.sdp },
                            ).orFail()
                    }
                    alice.createDataChannel("chat").orFail()
                    exchange(alice, bob)
                    alice.awaitConnected().orFail()
                    bob.awaitConnected().orFail()
                    exchange(bob, alice)
                    alice.restartIce()
                    exchange(alice, bob)
                    alice.awaitConnected().orFail()
                    bob.restartIce()
                    exchange(bob, alice)
                    // All of it in one text, and an offer that is taken back.
                    texts +=
                        alice
                            .setLocalDescriptionWithCandidates(5.seconds)
                            .orFail()
                            .description
                            .inTheGrammar()
                            .sdp
                    alice.rollback().orFail()
                }
                val kinds = told.filter { it.isNotEmpty() }.map { it.substringAfter(" typ ").substringBefore(' ') }.toSet()
                assertTrue(kinds.containsAll(setOf("host", "relay")), "$names, $offer: $kinds")
                assertEquals(names == HostNames.Published, told.any { ".local" in it })
                assertEquals(9, texts.size)
                assertTrue("typ relay" in texts.last(), texts.last())
            }
        }
    }
}

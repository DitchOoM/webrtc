package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Whatever text the peer's signalling brings, the calls that take it throw a [WebRtcException] of the kind [WebRtcErrorKind.Peer] or nothing: an
 * application that catches what is documented has caught it, and does not look for the mistake in itself.
 */
class WhatSignallingBringsTest {
    private suspend fun refusedAsThePeers(
        what: String,
        call: suspend () -> Unit,
    ): Boolean =
        try {
            call()
            false
        } catch (e: WebRtcException) {
            assertIs<WebRtcErrorKind.Peer>(e.kind, what)
            true
        }

    @Test
    fun aDescriptionOutOfTurnIsThePeersAndSaysWhen() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), hostAt(ALICE, 4000))
            val unasked = unusableOf { pc.setRemoteDescription(Description.Answer("v=0")) }
            assertEquals<SdpRejectReason>(SdpRejectReason.OutOfTurn(SignalingState.Stable, SdpType.Answer), unasked)
            // Ours in the wrong state is our own mistake.
            assertIs<WebRtcErrorKind.UsedWrongly.WrongState>(kindOf { pc.createAnswer() })
        }

    /** A real offer and answer with a piece cut out, doubled, or replaced, at places a seed chooses. */
    @Test
    fun noDamagedDescriptionThrowsAnythingElse() =
        runTest {
            val net = testNet()
            val alice = NativePeerConnection(backgroundScope, net, hostAt(ALICE, 4000))
            val offer = alice.setLocalDescriptionWithCandidates().description.sdp
            val random = Random(7)
            var refused = 0
            repeat(400) { n ->
                val damaged = damage(offer, random)
                val bob = NativePeerConnection(backgroundScope, net, hostAt(BOB, 5000))
                if (refusedAsThePeers("$n: $damaged") { bob.setRemoteDescription(Description.Offer(damaged)) }) refused++
                bob.close()
            }
            assertTrue(refused in 20..380, "$refused of 400 were refused, so this shows little")
        }

    @Test
    fun noCandidateThrowsAnythingElse() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val good = p.toldByAlice.first()
            val random = Random(11)
            val lines =
                List(300) { damage(good, random) } +
                    listOf("", " ", "candidate:", "a=" + good, "\u0000", "candidate:1 1 udp 99999999999 1.2.3.4 70000 typ host")
            for (line in lines) {
                for (section in listOf<Pair<String?, Int?>>(
                    "0" to null,
                    "nowhere" to null,
                    null to 0,
                    null to 99,
                    null to null,
                    "" to -1,
                )) {
                    refusedAsThePeers("$line at $section") {
                        p.bob.addIceCandidate(IceCandidateInit(line, section.first, section.second, "other").toTrickle())
                    }
                }
                p.bob.addIceCandidate(IceTrickle.EndOfCandidates(CandidateGeneration.Untagged))
            }
            assertIs<PeerConnectionState.Connected>(p.bob.connectionState.value, "and the session goes on")
        }

    private fun damage(
        text: String,
        random: Random,
    ): String {
        val at = random.nextInt(text.length)
        val end = random.nextInt(at, minOf(text.length, at + 40) + 1)
        val middle =
            when (random.nextInt(4)) {
                0 -> ""
                1 -> text.substring(at, end).repeat(2)
                2 -> listOf("-1", "99999999999999999999", ":", "\r\n", "\u00e4", " ", "a=", "m=").random(random)
                else -> text.substring(at, end).reversed()
            }
        return text.substring(0, at) + middle + text.substring(end)
    }
}

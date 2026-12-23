package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A peer may send its candidates before its description is applied. They are kept, but not without end: the newest [LIMIT], as the ICE
 * agent keeps those of a generation it does not know yet, and each that is dropped is reported.
 */
class CandidatesBeforeTheirDescriptionTest {
    private fun line(n: Int): String = "candidate:$n 1 udp ${2130706431 - n} 10.0.9.${n + 1} 9 typ host"

    private fun TestScope.dropped(pc: NativePeerConnection): List<SessionDiagnostic.RemoteCandidateDiscarded> {
        val all = ArrayList<SessionDiagnostic.RemoteCandidateDiscarded>()
        backgroundScope.launch { pc.diagnostics.collect { if (it is SessionDiagnostic.RemoteCandidateDiscarded) all += it } }
        testScheduler.runCurrent()
        return all
    }

    private fun overflow(
        n: Int,
        generation: CandidateGeneration,
    ) = SessionDiagnostic.RemoteCandidateDiscarded(line(n), CandidateDiscardReason.UnappliedGenerationOverflow(generation))

    @Test
    fun beforeAnyDescription() =
        runTest {
            val net = testNet()
            val alice = NativePeerConnection(backgroundScope, net, hostAt(ALICE, 4000))
            val bob = NativePeerConnection(backgroundScope, net, hostAt(BOB, 5000))
            val dropped = dropped(bob)
            for (n in 0 until LIMIT + 5) bob.addIceCandidate(line(n))
            bob.addIceCandidate("candidate:1 1 udp 2130706431 $ALICE 4000 typ host")
            testScheduler.runCurrent()
            assertEquals(List(6) { overflow(it, CandidateGeneration.Untagged) }, dropped)
            alice.offerTo(bob)
            bob.answerTo(alice)
            TwoPeers.connected(bob)
        }

    @Test
    fun forAnOfferThatWaitsForItsAnswer() =
        runTest {
            val net = testNet()
            val alice = NativePeerConnection(backgroundScope, net, hostAt(ALICE, 4000))
            val bob = NativePeerConnection(backgroundScope, net, hostAt(BOB, 5000))
            val dropped = dropped(bob)
            val offer = alice.offerTo(bob)
            val hers = CandidateGeneration.Tagged(Ufrag(ufragOf(offer)))
            for (n in 0 until LIMIT + 5) bob.addIceCandidate(line(n), hers)
            // The same offer once more is no other offer: what was heard for it stays, and so does the limit.
            bob.setRemoteDescription(SdpType.Offer, offer)
            bob.addIceCandidate("candidate:1 1 udp 2130706431 $ALICE 4000 typ host", hers)
            testScheduler.runCurrent()
            assertEquals(List(6) { overflow(it, hers) }, dropped)
            bob.answerTo(alice)
            TwoPeers.connected(bob)
        }

    private companion object {
        const val LIMIT = 32
    }
}

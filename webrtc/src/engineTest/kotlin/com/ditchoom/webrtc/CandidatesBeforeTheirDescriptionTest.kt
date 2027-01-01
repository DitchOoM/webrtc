package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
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
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, hostAt(ALICE, 4000))
            val bob = session(backgroundScope, net, hostAt(BOB, 5000))
            val dropped = dropped(bob)
            for (n in 0 until LIMIT + 5) bob.addIceCandidate(line(n)).orFail()
            bob.addIceCandidate("candidate:1 1 udp 2130706431 $ALICE 4000 typ host").orFail()
            testScheduler.runCurrent()
            assertEquals(List(6) { overflow(it, CandidateGeneration.Untagged) }, dropped)
            alice.offerTo(bob)
            bob.answerTo(alice)
            TwoPeers.connected(bob)
        }

    @Test
    fun forAnOfferThatWaitsForItsAnswer() =
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, hostAt(ALICE, 4000))
            val bob = session(backgroundScope, net, hostAt(BOB, 5000))
            val dropped = dropped(bob)
            val offer = alice.offerTo(bob)
            val hers = CandidateGeneration.Tagged(Ufrag(ufragOf(offer)))
            for (n in 0 until LIMIT + 5) bob.addIceCandidate(line(n), hers).orFail()
            // The same offer once more is no other offer: what was heard for it stays, and so does the limit.
            bob.setRemoteDescription(SdpType.Offer, offer).orFail()
            bob.addIceCandidate("candidate:1 1 udp 2130706431 $ALICE 4000 typ host", hers).orFail()
            testScheduler.runCurrent()
            assertEquals(List(6) { overflow(it, hers) }, dropped)
            bob.answerTo(alice)
            TwoPeers.connected(bob)
        }

    private companion object {
        const val LIMIT = 32
    }
}

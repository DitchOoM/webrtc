package com.ditchoom.webrtc

import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SignalingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * A description that names no certificate this library could check can never lead to a session (RFC 8827 section 6.5, RFC 9429 section
 * 5.8.3). The call that is given it says so, and everything is as it was: the next good description works.
 */
class DescriptionsThatCanNeverWorkTest {
    private enum class Without(
        val change: (String) -> String,
    ) {
        AnyFingerprint({ sdp -> sdp.lines().filterNot { it.startsWith("a=fingerprint:") }.joinToString("\r\n") }),
        OneOfAHashWeCompare({ sdp ->
            sdp.replace(valueOf(sdp, "a=fingerprint:"), "sha-512 " + List(64) { "5A" }.joinToString(":"))
        }),
        AWholeDigest({ sdp -> sdp.replace(valueOf(sdp, "a=fingerprint:"), "sha-256 5A:5A") }),
    }

    private suspend fun refused(
        at: NativePeerConnection,
        description: Description,
        why: String,
    ) {
        val state = at.connectionState.value
        val negotiation = at.negotiation.value
        val error = unusableOf(why) { at.setRemoteDescription(description) }
        assertEquals(SdpRejectReason.NoUsableFingerprint, error, why)
        assertEquals(state, at.connectionState.value, why)
        assertSame(negotiation, at.negotiation.value, why)
    }

    @Test
    fun aFirstOfferIsRefusedAndTheNextOneIsTaken() =
        sessionTest {
            for (without in Without.entries) {
                val p = TwoPeers(backgroundScope, testNet())
                val chat = p.alice.createDataChannel().orFail()
                val offer = p.alice.setLocalDescription().orFail()
                refused(p.bob, Description.Offer(without.change(offer.sdp)), "$without")
                assertEquals(SignalingState.Stable, p.bob.negotiation.value.state)
                p.bob.setRemoteDescription(offer).orFail()
                p.alice.setRemoteDescription(p.bob.setLocalDescription().orFail()).orFail()
                assertEquals("works", TwoPeers.echo(chat, "works"), "$without")
                p.alice.close()
                p.bob.close()
            }
        }

    @Test
    fun aFirstAnswerIsRefusedAndTheRealOneIsTaken() =
        sessionTest {
            for (without in Without.entries) {
                val p = TwoPeers(backgroundScope, testNet())
                val chat = p.alice.createDataChannel().orFail()
                p.alice.offerTo(p.bob)
                val answer = p.bob.setLocalDescription().orFail()
                refused(p.alice, Description.Answer(without.change(answer.sdp)), "$without")
                refused(p.alice, Description.ProvisionalAnswer(without.change(answer.sdp)), "$without")
                p.alice.setRemoteDescription(answer).orFail()
                assertEquals("works", TwoPeers.echo(chat, "works"), "$without")
                p.alice.close()
                p.bob.close()
            }
        }

    /** One bad signalling message does not end a session that carries data. */
    @Test
    fun aLaterOneIsRefusedAndTheSessionGoesOn() =
        sessionTest {
            for (without in Without.entries) {
                val p = TwoPeers(backgroundScope, testNet())
                val chat = p.connect()
                val offer = p.alice.createOffer().orFail()
                p.alice.setLocalDescription(offer).orFail()
                refused(p.bob, Description.Offer(without.change(offer.sdp)), "$without")
                p.bob.setRemoteDescription(offer).orFail()
                val answer = p.bob.setLocalDescription().orFail()
                refused(p.alice, Description.Answer(without.change(answer.sdp)), "$without")
                assertEquals("works", TwoPeers.echo(chat, "works"), "$without")
                p.alice.setRemoteDescription(answer).orFail()
                assertEquals("works", TwoPeers.echo(chat, "works"), "$without")
                p.alice.close()
                p.bob.close()
            }
        }
}

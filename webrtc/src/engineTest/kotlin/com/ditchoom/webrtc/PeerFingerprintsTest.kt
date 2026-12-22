package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** RFC 8122 section 5: the certificate must match one of the SHA-256 fingerprints of the section that carries the data channel. */
class PeerFingerprintsTest {
    private val other = "sha-256 " + List(32) { "5A" }.joinToString(":")
    private val sha512 = "sha-512 " + List(64) { "5A" }.joinToString(":")
    private val sha1 = "sha-1 " + List(20) { "5A" }.joinToString(":")

    /** Bob sees alice's offer as [seen] rewrites it; the rewrite gets the text and alice's own fingerprint. */
    private suspend fun TestScope.answered(seen: (String, String) -> String): TwoPeers {
        val p = TwoPeers(backgroundScope, testNet())
        val offer = p.alice.createOffer()
        p.alice.setLocalDescription(SdpType.Offer, offer)
        p.bob.setRemoteDescription(SdpType.Offer, seen(offer, valueOf(offer, "a=fingerprint:")))
        p.bob.answerTo(p.alice)
        return p
    }

    private fun lines(vararg fingerprints: String): (String, String) -> String =
        { offer, own ->
            offer.replace("a=fingerprint:$own", fingerprints.joinToString("\r\n") { "a=fingerprint:" + if (it == OWN) own else it })
        }

    @Test
    fun anyOfSeveralLinesMayBeThePeers() =
        runTest {
            for (order in listOf(arrayOf(other, OWN), arrayOf(OWN, other), arrayOf(sha1, OWN), arrayOf(sha512, other, OWN))) {
                val p = answered(lines(*order))
                TwoPeers.connected(p.bob)
                p.alice.close()
                p.bob.close()
            }
        }

    @Test
    fun theHashNameIsReadInAnyCase() =
        runTest {
            TwoPeers.connected(
                answered {
                    offer,
                    own,
                    ->
                    offer.replace(own, own.replace("sha-256", "SHA-256"))
                }.bob,
            )
        }

    @Test
    fun aCertificateThatMatchesNoneIsAMismatch() =
        runTest { assertEquals(dtls(DtlsFailureReason.FingerprintMismatch), TwoPeers.failed(answered(lines(other, sha1)).bob)) }

    /** Lines of a hash we cannot compare do not count, and are not taken for a match. */
    @Test
    fun noLineOfAHashWeCompareIsATypedFailure() =
        runTest { assertEquals(dtls(DtlsFailureReason.FingerprintMissing), TwoPeers.failed(answered(lines(sha512, sha1)).bob)) }

    @Test
    fun theDataSectionCountsAndNotTheOneBeforeIt() =
        runTest {
            val p =
                answered { offer, _ ->
                    offer.replace(
                        "m=application",
                        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\nc=IN IP4 0.0.0.0\r\na=mid:audio\r\na=ice-ufrag:abcd\r\n" +
                            "a=ice-pwd:abcdefghijklmnopqrstuvwx\r\na=fingerprint:$other\r\na=setup:actpass\r\nm=application",
                    )
                }
            TwoPeers.connected(p.bob)
        }

    /** RFC 9143 section 7.1.3: a bundled section may leave its transport's lines to the first section of the group. */
    @Test
    fun aBundledDataSectionWithoutLinesTakesThoseOfItsTaggedSection() =
        runTest {
            val p =
                answered { offer, own ->
                    val moved =
                        offer.lines().filter { l ->
                            listOf("a=ice-ufrag", "a=ice-pwd", "a=fingerprint", "a=setup", "a=tls-id").any { l.startsWith(it) }
                        }
                    offer
                        .lines()
                        .filter { it !in moved }
                        .joinToString("\r\n")
                        .replace("a=group:BUNDLE ", "a=group:BUNDLE audio ")
                        .replace(
                            "m=application",
                            "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\nc=IN IP4 0.0.0.0\r\na=mid:audio\r\n" + moved.joinToString("\r\n") +
                                "\r\nm=application",
                        ).also { check(own in it) }
                }
            TwoPeers.connected(p.bob)
        }

    /** RFC 8842 section 3.1: a set that changed asks for a new association, which this session does not begin under the old one. */
    @Test
    fun aSetThatChangesInARenegotiationIsRefused() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val offer = p.alice.createOffer()
            p.alice.setLocalDescription(SdpType.Offer, offer)
            p.bob.setRemoteDescription(SdpType.Offer, lines(OWN, other)(offer, valueOf(offer, "a=fingerprint:")))
            p.bob.setLocalDescription(SdpType.Answer, p.bob.createAnswer())
            assertEquals(dtls(DtlsFailureReason.NewAssociationRequested), TwoPeers.failed(p.bob))
        }

    private fun dtls(reason: DtlsFailureReason) = PeerConnectionFailureReason.Dtls(reason)

    private companion object {
        const val OWN = "own"
    }
}

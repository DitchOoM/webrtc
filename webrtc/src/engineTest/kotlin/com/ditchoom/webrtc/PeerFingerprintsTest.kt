package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.test.TestScope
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
        val offer =
            p.alice
                .createOffer()
                .orFail()
                .sdp
        p.alice.setLocalDescription(SdpType.Offer, offer).orFail()
        p.bob.setRemoteDescription(SdpType.Offer, seen(offer, valueOf(offer, "a=fingerprint:"))).orFail()
        p.bob.answerTo(p.alice)
        return p
    }

    private fun lines(vararg fingerprints: String): (String, String) -> String =
        { offer, own ->
            offer.replace("a=fingerprint:$own", fingerprints.joinToString("\r\n") { "a=fingerprint:" + if (it == OWN) own else it })
        }

    @Test
    fun anyOfSeveralLinesMayBeThePeers() =
        sessionTest {
            for (order in listOf(arrayOf(other, OWN), arrayOf(OWN, other), arrayOf(sha1, OWN), arrayOf(sha512, other, OWN))) {
                val p = answered(lines(*order))
                TwoPeers.connected(p.bob)
                p.alice.close()
                p.bob.close()
            }
        }

    @Test
    fun theHashNameIsReadInAnyCase() =
        sessionTest {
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
        sessionTest {
            assertEquals(
                dtls(DtlsEnd.Failed.Peer.Unverified.OtherCertificate),
                TwoPeers.failed(answered(lines(other, sha1)).bob),
            )
        }

    @Test
    fun theDataSectionCountsAndNotTheOneBeforeIt() =
        sessionTest {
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
        sessionTest {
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

    /**
     * RFC 9143 section 7.1.3: in an answer only the tagged section speaks for the transport of the bundle. Lines in the others are ignored,
     * and so they cannot name another peer.
     */
    @Test
    fun inAnAnswerTheTaggedSectionCountsAndNotTheDataSection() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.alice.offerTo(p.bob)
            val answer =
                p.bob
                    .createAnswer()
                    .orFail()
                    .sdp
            p.bob.setLocalDescription(SdpType.Answer, answer).orFail()
            val transport = answer.lines().filter { l -> listOf("a=ice-", "a=fingerprint", "a=setup", "a=tls-id").any { l.startsWith(it) } }
            val seen =
                answer
                    .replace("a=group:BUNDLE ", "a=group:BUNDLE audio ")
                    .replace(valueOf(answer, "a=fingerprint:"), other)
                    .replace(valueOf(answer, "a=ice-ufrag:"), "abcd")
                    .replace(
                        "m=application",
                        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\nc=IN IP4 0.0.0.0\r\na=mid:audio\r\n" + transport.joinToString("\r\n") +
                            "\r\nm=application",
                    )
            p.alice.setRemoteDescription(SdpType.Answer, seen).orFail()
            TwoPeers.connected(p.alice)
        }

    /** The two belong together: half of a pair in one place is not completed from another. */
    @Test
    fun credentialsAreReadFromOnePlace() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val offer =
                p.alice
                    .createOffer()
                    .orFail()
                    .sdp
            val password = "a=ice-pwd:" + valueOf(offer, "a=ice-pwd:")
            val split = offer.replace("$password\r\n", "").replace("m=application", "$password\r\nm=application")
            val error = unusableOf { p.bob.setRemoteDescription(SdpType.Offer, split) }
            assertEquals(SdpRejectReason.MissingIceCredentials, error)
            assertEquals(SignalingState.Stable, p.bob.negotiation.value.state)
        }

    /** RFC 8842 section 3.1: a set that changed asks for a new association, which this session does not begin under the old one. */
    @Test
    fun aSetThatChangesInARenegotiationIsRefused() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val offer =
                p.alice
                    .createOffer()
                    .orFail()
                    .sdp
            p.alice.setLocalDescription(SdpType.Offer, offer).orFail()
            p.bob.setRemoteDescription(SdpType.Offer, lines(OWN, other)(offer, valueOf(offer, "a=fingerprint:"))).orFail()
            p.bob
                .setLocalDescription(
                    SdpType.Answer,
                    p.bob
                        .createAnswer()
                        .orFail()
                        .sdp,
                ).orFail()
            assertEquals(dtls(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity), TwoPeers.failed(p.bob))
        }

    private fun dtls(reason: DtlsEnd.Failed) = PeerConnectionFailureReason.Dtls(reason)

    private companion object {
        const val OWN = "own"
    }
}

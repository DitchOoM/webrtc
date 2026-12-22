package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sdp.Mid
import com.ditchoom.webrtc.sdp.SdpRejectReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What an application writes on its own wire and reads back. */
class SignallingFormsTest {
    private val line = "candidate:1 1 udp 1 10.0.0.1 4000 typ host"
    private val tagged = CandidateGeneration.Tagged(Ufrag("abcd"))

    @Test
    fun aDescriptionComesBackFromItsTwoTexts() {
        for (d in listOf(Description.Offer("o"), Description.Answer("a"), Description.ProvisionalAnswer("p"))) {
            assertEquals(d, Description.of(d.typeName, d.sdp))
        }
        assertEquals("pranswer", Description.ProvisionalAnswer("p").typeName)
    }

    @Test
    fun aWordThatNamesNoDescriptionIsRefusedWithTheWord() {
        for (word in listOf("rollback", "", "OFFER")) {
            val refused = assertFailsWith<WebRtcException> { Description.of(word, "") }
            assertEquals<WebRtcErrorKind>(
                WebRtcErrorKind.Peer.UnusableDescription(SdpRejectReason.UnknownDescriptionType(word)),
                refused.kind,
            )
        }
    }

    @Test
    fun aCandidateComesBackFromABrowsersFourFields() {
        val all =
            listOf(
                IceTrickle.Candidate(line, MediaSection.ByMid(Mid("0")), tagged),
                IceTrickle.Candidate(line, MediaSection.ByIndex(2), CandidateGeneration.Untagged),
                IceTrickle.EndOfCandidates(tagged),
                IceTrickle.EndOfCandidates(CandidateGeneration.Untagged),
            )
        for (trickle in all) assertEquals(trickle, trickle.toInit().toTrickle())
    }

    /** A browser writes both; the mid is the one that stands when sections are recycled. */
    @Test
    fun ofMidAndIndexTheMidCounts() {
        val read = IceCandidateInit(line, "data", 0, "abcd").toTrickle()
        assertEquals(IceTrickle.Candidate(line, MediaSection.ByMid(Mid("data")), tagged), read)
    }

    /** Both numbers and both texts come out of the peer's JSON. */
    @Test
    fun aCandidateThatNamesNoSectionIsThePeersMistake() {
        val noSection = WebRtcErrorKind.Peer.UnusableCandidate(CandidateRejectReason.NoSection)
        for (mid in listOf(null, "", " ")) {
            for (index in listOf(null, -1, Int.MIN_VALUE)) {
                assertEquals<WebRtcErrorKind>(noSection, kindOf("$mid $index") { IceCandidateInit(line, mid, index, "abcd").toTrickle() })
            }
            // Its end belongs to no section, so there it is no mistake.
            assertEquals(IceTrickle.EndOfCandidates(tagged), IceCandidateInit("", mid, -1, "abcd").toTrickle())
            assertEquals(IceTrickle.Candidate(line, MediaSection.ByIndex(0), tagged), IceCandidateInit(line, mid, 0, "abcd").toTrickle())
        }
        assertEquals<WebRtcErrorKind>(noSection, kindOf { MediaSection.ByIndex(-1) })
    }

    @Test
    fun anEmptyUfragIsNoUfrag() {
        assertFailsWith<IllegalArgumentException> { Ufrag("") }
        assertEquals(CandidateGeneration.Untagged, IceCandidateInit(line, "0", null, "").toTrickle().generation)
    }
}

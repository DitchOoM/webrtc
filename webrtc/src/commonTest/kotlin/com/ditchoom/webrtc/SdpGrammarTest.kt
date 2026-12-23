package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.CandidatePrivacy
import com.ditchoom.webrtc.ice.CandidateType
import com.ditchoom.webrtc.ice.ComponentId
import com.ditchoom.webrtc.ice.Foundation
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceCandidateLine
import com.ditchoom.webrtc.ice.IceTransport
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Every shape a candidate of ours can have, and that [SdpGrammar] is as strict as it says. */
class SdpGrammarTest {
    private val addresses =
        listOf(
            "10.0.0.1",
            "255.255.255.255",
            "0.0.0.0",
            "2001:db8:aaaa:bbbb:cccc:dddd:eeee:ffff",
            "fd00::1",
            "2001:db8::1:0:0:1",
            "::ffff:10.0.0.1",
        ).flatMap { listOf(addressOf(it, 1), addressOf(it, 65_535)) }

    private fun candidates(at: TransportAddress): List<IceCandidate> {
        val related = addressOf("192.168.111.222", 54_321)
        return listOf(IceCandidate.host(at)) +
            listOf(related, addressOf("fd00:1:2:3:4:5:6:7", 9)).flatMap { base ->
                listOf(
                    IceCandidate.ServerReflexive(
                        address = at,
                        base = base,
                        component = ComponentId.Rtp,
                        transport = IceTransport.Udp,
                        foundation = Foundation.of(CandidateType.ServerReflexive, base.ip.toString(), "203.0.113.203", IceTransport.Udp),
                        priority = IceCandidate.computePriority(CandidateType.ServerReflexive, ComponentId.Rtp),
                        relatedAddress = base,
                    ),
                    IceCandidate.Relayed(
                        address = at,
                        component = ComponentId.Rtp,
                        transport = IceTransport.Udp,
                        foundation = Foundation.of(CandidateType.Relayed, at.ip.toString(), at.ip.toString(), IceTransport.Udp),
                        priority = IceCandidate.computePriority(CandidateType.Relayed, ComponentId.Rtp),
                        relatedAddress = base,
                    ),
                )
            }
    }

    @Test
    fun everyCandidateLineIsInTheGrammar() {
        val generations = listOf(CandidateGeneration.Untagged, CandidateGeneration.Tagged(Ufrag("aB9+/xyz")))
        var lines = 0
        for (candidate in addresses.flatMap(::candidates)) {
            for (generation in generations) {
                for (privacy in listOf(CandidatePrivacy.Disclosed, CandidatePrivacy.RelatedHidden)) {
                    val line = IceCandidateLine.format(candidate, generation, privacy)
                    assertNull(SdpGrammar.candidateFault(line), line)
                    lines++
                }
            }
        }
        assertEquals(addresses.size * 5 * 4, lines)
    }

    /** Each of these was cut out of a valid line, and none of them passes. */
    @Test
    fun theGrammarTakesNothingElse() {
        val valid = "candidate:1a2B+/ 1 udp 2130706431 10.0.0.1 4000 typ srflx raddr 192.168.0.1 rport 5 ufrag abcd"
        assertNull(SdpGrammar.candidateFault(valid))
        for ((part, wrong) in listOf(
            "1a2B+/" to "host:10.0.0.1:-:udp",
            "1a2B+/" to "",
            "1a2B+/" to "a".repeat(33),
            " 1 udp" to " 257 udp",
            "2130706431" to "2147483648",
            "10.0.0.1" to "10.0.0.256",
            "10.0.0.1" to "fe80::1%en0",
            "10.0.0.1" to "[fd00::1]",
            "10.0.0.1" to "1:2:3:4:5:6:7",
            "4000" to "65536",
            "typ srflx" to "srflx",
            " raddr 192.168.0.1 rport 5" to "",
            "rport 5" to "",
            " abcd" to "",
        )) {
            assertNotNull(SdpGrammar.candidateFault(valid.replace(part, wrong)), "$part as $wrong")
        }
        val sdp =
            listOf(
                "v=0",
                "o=- 1 2 IN IP4 127.0.0.1",
                "s=-",
                "t=0 0",
                "a=group:BUNDLE 0",
                "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
                "c=IN IP4 0.0.0.0",
                "a=mid:0",
            ).joinToString("") { "$it\r\n" }
        assertEquals(emptyList(), SdpGrammar.faultsOf(sdp))
        for ((part, wrong) in listOf(
            "v=0" to "v=1",
            "o=- 1 2" to "o=- -1 2",
            "o=- 1" to "o=a b 1",
            "t=0 0\r\na=group:BUNDLE 0" to "a=group:BUNDLE 0\r\nt=0 0",
            "BUNDLE 0" to "BUNDLE 1",
            "c=IN IP4 0.0.0.0" to "c=IN IP6 0.0.0.0",
            "a=mid:0\r\n" to "a=mid:0",
            "a=mid:0\r\n" to "a=mid:0\n",
            "a=mid:0" to "a=mid:0\r\na=mid:0",
            "a=mid:0" to "a=mid:0\r\na=ice-pwd:short",
            "a=mid:0" to "a=mid:0\r\na=unheard-of:1",
            "a=mid:0" to "a=mid:0\r\na=setup:Active",
        )) {
            assertEquals(false, SdpGrammar.faultsOf(sdp.replace(part, wrong)).isEmpty(), "$part as $wrong")
        }
    }
}

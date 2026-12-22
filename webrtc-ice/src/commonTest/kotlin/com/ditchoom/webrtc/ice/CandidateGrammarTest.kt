package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every kind of candidate we write is in the grammar of RFC 8839 section 5.1. */
class CandidateGrammarTest {
    private val ip4 = TransportAddress(IpAddress.V4(0x0A000001u), 4000u)
    private val ip6 = TransportAddress(checkNotNull(IpAddress.V6.parse("2001:db8:aaaa:bbbb:cccc:dddd:eeee:ffff")), 65_535u)

    private fun priorityOf(type: CandidateType) = IceCandidate.computePriority(type, ComponentId.Rtp)

    private fun foundationOf(
        type: CandidateType,
        base: TransportAddress,
    ) = Foundation.of(type, base.ip.toString(), "198.51.100.1", IceTransport.Udp)

    @Test
    fun hostReflexiveAndRelayedOnBothFamilies() {
        val lines =
            listOf(ip4 to ip4, ip6 to ip6, ip4 to ip6).flatMap { (address, base) ->
                val reflexive = CandidateType.ServerReflexive
                val relayed = CandidateType.Relayed
                listOf(
                    IceCandidate.host(address),
                    IceCandidate.ServerReflexive(
                        address,
                        base,
                        ComponentId.Rtp,
                        IceTransport.Udp,
                        foundationOf(reflexive, base),
                        priorityOf(reflexive),
                        base,
                    ),
                    IceCandidate.Relayed(
                        address,
                        ComponentId.Rtp,
                        IceTransport.Udp,
                        foundationOf(relayed, address),
                        priorityOf(relayed),
                        base,
                    ),
                ).map(IceCandidateLine::format)
            }
        assertEquals(emptyList(), faults(lines))
        assertEquals(emptyList(), faults(lines.map { it + " generation 0 ufrag abcd" }))
    }

    @Test
    fun theGrammarRefusesWhatIsNotInIt() {
        val good = IceCandidateLine.format(IceCandidate.host(ip4))
        val id = good.substringBefore(' ').removePrefix("candidate:")
        for (wrong in listOf("host:10.0.0.1:-:udp", "10.0.0.1", "", "a".repeat(33), "a-b", "a_b")) {
            assertEquals("the foundation", CandidateGrammar.faultOf(good.replaceFirst(id, wrong)), wrong)
        }
        assertEquals("the port", CandidateGrammar.faultOf(good.replace("4000", "70000")))
        assertEquals("the address", CandidateGrammar.faultOf(good.replace(" 10.0.0.1 ", " 10.0.0.256 ")))
    }

    private fun faults(lines: List<String>) = lines.mapNotNull { line -> CandidateGrammar.faultOf(line)?.let { "$it: $line" } }
}

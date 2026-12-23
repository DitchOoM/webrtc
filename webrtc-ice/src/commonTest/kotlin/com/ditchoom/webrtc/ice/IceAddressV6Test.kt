package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The text to address bridge of ICE's edge ([transportAddressOrNull]) for IPv6: a literal without brackets reads as a v6
 * [TransportAddress], an embedded v4 form reads as the mapped address, and a v4 literal is unchanged. The old socket-address
 * converters this file once covered are gone with the buffer-flow channel; the text form is what remains at the edge.
 */
class IceAddressV6Test {
    @Test
    fun v6_literal_converts_to_transport_address() {
        assertEquals(
            TransportAddress(IpAddress.V6(0x20010db800000000uL, 1uL), 5000u),
            transportAddressOrNull("2001:db8::1", 5000),
        )
    }

    @Test
    fun v6_transport_address_round_trips_through_its_text() {
        val original = TransportAddress(assertNotNull(IpAddress.V6.parse("2001:db8:a::9")), 6000u)
        assertEquals(original, transportAddressOrNull(original.ip.toString(), 6000), "round trips equal, no bracket contamination")
        assertEquals("2001:db8:a::9", original.ip.toString())
    }

    @Test
    fun embedded_v4_mapped_v6_resolves() {
        assertEquals(
            TransportAddress(IpAddress.V6(0uL, 0x0000ffff01020304uL), 7000u),
            transportAddressOrNull("::ffff:1.2.3.4", 7000),
        )
    }

    @Test
    fun v4_path_is_unchanged() {
        assertEquals(TransportAddress(IpAddress.V4(0x0A000001u), 4000u), transportAddressOrNull("10.0.0.1", 4000))
    }

    @Test
    fun a_bracketed_literal_or_a_bad_port_is_not_an_address() {
        assertNull(transportAddressOrNull("[2001:db8::1]", 5000))
        assertNull(transportAddressOrNull("2001:db8::1", 70000))
    }
}

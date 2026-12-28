package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.IpAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What this system itself says of the networks of its addresses. */
class NetworksOfThisHostTest {
    @Test
    fun everyAddressIsOnItsInterfaceAndOneThatIsNotHereOnNone() {
        val has = assertIs<InterfaceSnapshot.Enumerated>(systemInterfaceEnumerator().enumerate()).interfaces
        val port = UdpIceNetwork().use { it.enter().let { loop -> { ip: IpAddress -> loop.networkOf(ip, has) } } }
        val loopback = IpAddress.V4(0x7F000001u)
        val holders = has.filter { it.address.ip == loopback }.map { it.networkId }
        assertEquals<AddressNetwork>(AddressNetwork.Is(holders.single()), port(loopback))
        for ((ip, on) in has.groupBy { it.address.ip }) {
            val names = on.map { it.networkId }.toSet()
            assertEquals(if (names.size == 1) AddressNetwork.Is(names.single()) else AddressNetwork.NotKnown, port(ip))
        }
        assertEquals<AddressNetwork>(AddressNetwork.NotKnown, port(IpAddress.V4(0xCB007101u)), "203.0.113.1 is nobody's (RFC 5737)")
    }

    private inline fun <T> UdpIceNetwork.use(block: (UdpIceNetwork) -> T): T =
        try {
            block(this)
        } finally {
            close()
        }
}

package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals

class AddressNetworkTest {
    private val first = IpAddress.V4(0x0A000001u)
    private val second = IpAddress.V4(0x0A000002u)
    private val v6 = checkNotNull(IpAddress.V6.parse("2001:db8::1"))

    private fun on(
        network: String,
        address: IpAddress,
    ) = LocalInterface(NetworkId(network), TransportAddress(address, 0u))

    @Test
    fun theAddressesOfOneInterfaceAreOnOneNetwork() {
        val host = listOf(on("a", first), on("a", v6), on("b", second))
        assertEquals<AddressNetwork>(AddressNetwork.Is(NetworkId("a")), host.networkOf(first))
        assertEquals(host.networkOf(first), host.networkOf(v6))
        assertEquals<AddressNetwork>(AddressNetwork.Is(NetworkId("b")), host.networkOf(second))
    }

    /** Which one it leaves by nobody can say. */
    @Test
    fun anAddressNobodyHasOrTwoNetworksHaveIsNotKnown() {
        assertEquals<AddressNetwork>(AddressNetwork.NotKnown, emptyList<LocalInterface>().networkOf(first))
        assertEquals<AddressNetwork>(AddressNetwork.NotKnown, listOf(on("a", first)).networkOf(second))
        assertEquals<AddressNetwork>(AddressNetwork.NotKnown, listOf(on("a", first), on("b", first), on("a", first)).networkOf(first))
        assertEquals<AddressNetwork>(AddressNetwork.Is(NetworkId("a")), listOf(on("a", first), on("a", first)).networkOf(first))
    }
}

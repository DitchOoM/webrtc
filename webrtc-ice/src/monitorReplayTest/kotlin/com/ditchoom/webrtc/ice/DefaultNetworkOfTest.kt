package com.ditchoom.webrtc.ice

import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.webrtc.stun.IpAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import com.ditchoom.address.IpAddress as SocketIpAddress
import com.ditchoom.network.NetworkId as SocketNetworkId

/** What a session hears of the default network, for each thing the system's monitor can say. */
class DefaultNetworkOfTest {
    private val wifi = SocketNetworkId.Link(NetworkKind.Wifi, 7)
    private val mobile = SocketNetworkId.Link(NetworkKind.Cellular, 8)
    private val addresses = LinkAddresses.Reported(mapOf(wifi to setOf(SocketIpAddress("10.0.0.7"), SocketIpAddress("2001:db8::7"))))

    private fun working(id: SocketNetworkId) = NetworkState.Routable(id, InternetAccess.Observed.Confirmed)

    @Test
    fun itIsTheNetworkWithItsAddresses() {
        val told = assertIs<DefaultNetwork.Is>(defaultNetworkOf(working(wifi), addresses))
        assertEquals(setOf(IpAddress.V4(0x0A000007u), checkNotNull(IpAddress.V6.parse("2001:db8::7"))), told.addresses)
        assertEquals(
            told,
            defaultNetworkOf(NetworkState.Routable(wifi, InternetAccess.Observed.Pending), addresses),
            "the check of the internet changes nothing",
        )
    }

    @Test
    fun aNetworkWhoseAddressesAreNotKnownYetHasNone() {
        assertEquals(emptySet(), assertIs<DefaultNetwork.Is>(defaultNetworkOf(working(mobile), addresses)).addresses)
    }

    @Test
    fun aNetworkThatLeadsNowhereIsNone() {
        for (state in listOf(
            NetworkState.Offline,
            NetworkState.LinkLocal(wifi),
            NetworkState.Routable(wifi, InternetAccess.Observed.Blocked(BlockReason.CaptivePortal)),
            NetworkState.Routable(wifi, InternetAccess.Observed.Blocked(BlockReason.Suspended)),
        )) {
            assertEquals(DefaultNetwork.None, defaultNetworkOf(state, addresses), "$state")
        }
    }

    @Test
    fun aMonitorThatDoesNotKnowSaysNothing() {
        assertEquals(DefaultNetwork.Untold, defaultNetworkOf(working(wifi), LinkAddresses.NotReported))
        assertEquals(DefaultNetwork.Untold, defaultNetworkOf(NetworkState.Unknown, addresses))
    }
}

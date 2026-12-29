@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.network.Bindable
import com.ditchoom.transport.network.beside
import com.ditchoom.transport.network.defaultRouteOf
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.network.NetworkId as SystemNetworkId

/**
 * Which network has an address of this host, as what a socket is bound to.
 *
 * A system with one table of routes for each network (Android) sends what a socket writes by the default network's, whatever address the socket has: when
 * the default moves, a socket that is bound to an address alone loses the way it had, although its network still works. One that is bound to its network keeps it.
 */
internal interface AddressNetworks {
    /** The binding for a socket at [address]: [NetworkBinding.DefaultRoute] when nobody says whose it is, or when it makes no difference here. It does not wait. */
    fun bindingOf(address: IpAddress): NetworkBinding

    /** Which network has [address], for whoever compares two of them. It does not wait. */
    fun networkOf(
        address: IpAddress,
        interfaces: List<LocalInterface>,
    ): AddressNetwork = interfaces.networkOf(address)

    fun close()

    /** The system goes by a socket's address, or has nothing else to be asked for. */
    object ByAddress : AddressNetworks {
        override fun bindingOf(address: IpAddress): NetworkBinding = NetworkBinding.DefaultRoute

        override fun close() = Unit
    }
}

/** Those of this platform. It may register with the system, so it is not for a main thread. */
internal expect fun systemAddressNetworks(): AddressNetworks

/** WebRTC goes around no VPN by itself. */
internal val WEBRTC_AROUND_VPN: AroundVpn = AroundVpn.Never

/** As [monitor] tells them, bound by [pinOf]. [closing] gives the monitor back. */
internal class MonitoredNetworks(
    private val monitor: NetworkMonitor,
    private val pinOf: (SystemNetworkId) -> Bindable,
    private val closing: () -> Unit,
) : AddressNetworks {
    /** Beside a VPN nothing is bound: a socket of the network below it would go round the tunnel where the VPN allows that, and tell the peer who we are. */
    override fun bindingOf(address: IpAddress): NetworkBinding {
        val owner = monitor.linkAddresses.value.networkOf(address) as? NetworkOfAddress.Is ?: return NetworkBinding.DefaultRoute
        val pin = (pinOf(owner.id) as? Bindable.To)?.pin ?: return NetworkBinding.DefaultRoute
        return when (val beside = WEBRTC_AROUND_VPN.beside(defaultRouteOf(monitor.state.value))) {
            is BesideDefault.May -> beside.on(pin)
            is BesideDefault.No -> NetworkBinding.DefaultRoute
        }
    }

    /** As the monitor says, and not by the interface: a network has a second one for the IPv4 address it lends to its applications. */
    override fun networkOf(
        address: IpAddress,
        interfaces: List<LocalInterface>,
    ): AddressNetwork {
        val id = (monitor.linkAddresses.value.networkOf(address) as? NetworkOfAddress.Is)?.id as? SystemNetworkId.Link
        return if (id == null) AddressNetwork.NotKnown else AddressNetwork.Is(id.asOurs())
    }

    override fun close() = closing()
}

internal sealed interface NetworkOfAddress {
    data object Unknown : NetworkOfAddress

    data class Is(
        val id: SystemNetworkId,
    ) : NetworkOfAddress
}

/** An address that a network lends to its applications is in no network's list (RFC 7335): it is of the one network that has no IPv4 address, if there is one only. */
internal fun LinkAddresses.networkOf(address: IpAddress): NetworkOfAddress {
    if (this !is LinkAddresses.Reported) return NetworkOfAddress.Unknown
    val ours = byLink.mapValues { (_, has) -> has.map { it.asOurs() } }
    val having =
        ours.filterValues { address in it }.ifEmpty {
            if (address.isLent) ours.filterValues { has -> has.none { it is IpAddress.V4 } } else emptyMap()
        }
    val id = having.keys.singleOrNull() ?: return NetworkOfAddress.Unknown
    return NetworkOfAddress.Is(id)
}

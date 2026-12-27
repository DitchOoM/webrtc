@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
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

    fun close()

    /** The system goes by a socket's address, or has nothing else to be asked for. */
    object ByAddress : AddressNetworks {
        override fun bindingOf(address: IpAddress): NetworkBinding = NetworkBinding.DefaultRoute

        override fun close() = Unit
    }
}

/** Those of this platform. It may register with the system, so it is not for a main thread. */
internal expect fun systemAddressNetworks(): AddressNetworks

/** As [monitor] tells them, bound by [bind]. [closing] gives the monitor back. */
internal class MonitoredNetworks(
    private val monitor: NetworkMonitor,
    private val bind: (SystemNetworkId) -> NetworkBinding,
    private val closing: () -> Unit,
) : AddressNetworks {
    override fun bindingOf(address: IpAddress): NetworkBinding =
        when (val owner = monitor.linkAddresses.value.networkOf(address)) {
            NetworkOfAddress.Unknown -> NetworkBinding.DefaultRoute
            is NetworkOfAddress.Is -> bind(owner.id)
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

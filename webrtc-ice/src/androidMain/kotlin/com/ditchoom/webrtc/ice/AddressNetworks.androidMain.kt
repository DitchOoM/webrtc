@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.network.androidOrNull
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.network.NetworkId as SystemNetworkId
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

/** By the network's handle. Without a `Context` or the permission nobody says which network has an address, and the system's default route is taken. */
internal actual fun systemAddressNetworks(): AddressNetworks {
    SocketNetworkMonitor.installedProcessDefaultOrNull()?.let {
        return MonitoredNetworks(it, ::handleOf, closing = {})
    } // the application's own
    val monitor =
        try {
            SocketNetworkMonitor.androidOrNull()
        } catch (
            // No permission, or too many callbacks already: socket's words for both are of this type, and only one of them is public.
            @Suppress("SwallowedException") e: IllegalStateException,
        ) {
            null
        }
    return if (monitor == null) AddressNetworks.ByAddress else MonitoredNetworks(monitor, ::handleOf, monitor::close)
}

private fun handleOf(id: SystemNetworkId): NetworkBinding =
    when (id) {
        is SystemNetworkId.Link -> NetworkBinding.Handle(id.handle)
        is SystemNetworkId.KindOnly, SystemNetworkId.Unidentified -> NetworkBinding.DefaultRoute
    }

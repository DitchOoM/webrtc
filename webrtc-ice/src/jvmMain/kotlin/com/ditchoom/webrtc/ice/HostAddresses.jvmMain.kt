package com.ditchoom.webrtc.ice

import com.ditchoom.network.defaultJvmNetworkMonitor

/** It names no kind of network and no network's addresses, so under a VPN rule only the address the system sends from is left. */
internal actual fun openHostMonitor(): HostMonitor {
    val monitor = defaultJvmNetworkMonitor()
    return HostMonitor.Of(monitor, monitor::close) { seen -> triggerOfAllThatIsSaid(monitor, seen) }
}

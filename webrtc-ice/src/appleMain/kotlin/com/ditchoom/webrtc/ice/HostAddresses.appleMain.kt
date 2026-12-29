package com.ditchoom.webrtc.ice

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.apple

/** Darwin chooses the interface by a bound socket's address. It names Wi-Fi, mobile, cable and a VPN, and which addresses each has. */
internal actual fun openHostMonitor(): HostMonitor {
    val monitor = NetworkMonitor.apple()
    return HostMonitor.Of(monitor, monitor::close) { seen -> triggerOfAllThatIsSaid(monitor, seen) }
}

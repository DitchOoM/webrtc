package com.ditchoom.webrtc.ice

import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.create

/** Linux needs a rule of its administrator to go by a socket's address. It names cable, Wi-Fi and most tunnels, and not which addresses they have. */
internal actual fun openHostMonitor(): HostMonitor {
    val monitor = NetworkMonitor.create()
    return HostMonitor.Of(monitor, monitor::close) { seen -> triggerOfAllThatIsSaid(monitor, seen) }
}

package com.ditchoom.webrtc.ice

import com.ditchoom.network.AndroidMonitorOpen
import com.ditchoom.network.openAndroid
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

/** Android says which network has an address. Without a `Context` or the permission nobody does, and only the address the system sends from is left. */
internal actual fun openHostMonitor(): HostMonitor {
    // The application's own stays open.
    SocketNetworkMonitor.installedProcessDefaultOrNull()?.let { return of(it) {} }
    val monitor =
        try {
            (SocketNetworkMonitor.openAndroid() as? AndroidMonitorOpen.Opened)?.monitor
        } catch (
            // No permission, or too many callbacks already: socket's words for both are of this type, and only one of them is public.
            @Suppress("SwallowedException") e: IllegalStateException,
        ) {
            null
        }
    return if (monitor == null) HostMonitor.None(ReactivityDegradation.NoAndroidContext) else of(monitor, monitor::close)
}

private fun of(
    monitor: SocketNetworkMonitor,
    closing: () -> Unit,
) = HostMonitor.Of(monitor, closing) { seen ->
    triggerFor(monitor.capability.mechanism, DEFAULT_INTERFACE_POLL_INTERVAL, open = { seen }, close = {})
}

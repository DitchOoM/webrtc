package com.ditchoom.webrtc.ice

import com.ditchoom.network.open
import kotlinx.coroutines.flow.map
import kotlin.time.Duration
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

/** Netlink on Linux and `NWPathMonitor` on Apple, both through `com.ditchoom:network-monitor`. */
internal actual fun platformInterfaceChangeTrigger(pollInterval: Duration): InterfaceChangeTrigger =
    InterfaceChangeTrigger.Signalled(
        platformMonitorSignals(
            open = { SocketNetworkMonitor.open() },
            signals = { monitor -> listOf(monitor.state.map { it.linkTopology() }, monitor.linkAddresses) },
            improvements = { monitor -> monitor.state.improvements() },
            defaults = { monitor -> monitor.defaultNetworks() },
            close = { it.close() },
        ),
    )

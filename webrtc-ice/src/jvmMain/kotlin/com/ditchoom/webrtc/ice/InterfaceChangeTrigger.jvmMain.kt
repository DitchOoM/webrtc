package com.ditchoom.webrtc.ice

import com.ditchoom.network.open
import kotlinx.coroutines.flow.map
import kotlin.time.Duration
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

/**
 * `com.ditchoom:network-monitor`'s own choice for this JVM: the routing socket from JDK 21 on (Linux and macOS), a poll of its own
 * below that and on Windows. It pushes to us either way. Which one it is, is not said here, because asking means opening it.
 */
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

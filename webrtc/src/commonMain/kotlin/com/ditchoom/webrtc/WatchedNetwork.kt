package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.DefaultNetwork
import com.ditchoom.webrtc.ice.DefaultNetworks
import com.ditchoom.webrtc.ice.InterfaceEnumerationFailure
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkImprovements
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.NetworkMonitorSupport
import com.ditchoom.webrtc.ice.systemNetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn

/** What [IceRestartPolicy.Automatic] watches. */
@InternalWebRtcApi
public sealed interface WatchedNetwork {
    /** Nothing: it is as with [IceRestartPolicy.Manual]. */
    @InternalWebRtcApi
    public data object None : WatchedNetwork

    @InternalWebRtcApi
    public class By(
        public val monitor: NetworkMonitor,
    ) : WatchedNetwork

    @InternalWebRtcApi
    public companion object {
        /** The monitor of this platform. It reads the interfaces, so it is not for a main thread. */
        public fun ofTheSystem(): WatchedNetwork =
            when (val support = systemNetworkMonitor()) {
                is NetworkMonitorSupport.Available -> By(support.monitor)
                is NetworkMonitorSupport.Unavailable -> None
            }
    }
}

/**
 * [monitor] for any number of connections, which register with the system once and hear all of it: Android allows an application a hundred callbacks, and
 * a monitor is made for one listener. It is heard while a connection listens. It runs in [scope]. What it throws is told to each of them.
 */
internal fun sharedMonitor(
    monitor: NetworkMonitor,
    scope: CoroutineScope,
): NetworkMonitor =
    if (monitor is NetworkImprovements && monitor is DefaultNetworks) {
        SharedSystemMonitor(monitor, monitor, monitor, scope)
    } else {
        SharedMonitor(monitor, scope)
    }

private open class SharedMonitor(
    private val monitor: NetworkMonitor,
    scope: CoroutineScope,
) : NetworkMonitor {
    private sealed interface Heard {
        class Has(
            val interfaces: List<LocalInterface>,
        ) : Heard

        class Threw(
            val why: Throwable,
        ) : Heard
    }

    private val heard =
        flow { emitAll(monitor.changes) }
            .map<_, Heard> { Heard.Has(it) }
            .catch { emit(Heard.Threw(it)) }
            .shareIn(scope, SharingStarted.WhileSubscribed())

    override fun interfaces(): List<LocalInterface> = monitor.interfaces()

    override val changes: Flow<List<LocalInterface>> =
        heard.map {
            when (it) {
                is Heard.Has -> it.interfaces
                is Heard.Threw -> throw it.why
            }
        }

    override val probeFailures: Flow<InterfaceEnumerationFailure> get() = monitor.probeFailures
}

/** Its [improvements] and its [defaultNetwork] are heard by any number of listeners as they are, while somebody listens to [changes]. */
private class SharedSystemMonitor(
    monitor: NetworkMonitor,
    private val better: NetworkImprovements,
    private val defaults: DefaultNetworks,
    scope: CoroutineScope,
) : SharedMonitor(monitor, scope),
    NetworkImprovements,
    DefaultNetworks {
    override val improvements: Flow<Unit> get() = better.improvements

    override val defaultNetwork: Flow<DefaultNetwork> get() = defaults.defaultNetwork
}

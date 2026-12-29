package com.ditchoom.webrtc.ice

import kotlin.time.Duration

/**
 * This platform's [InterfaceEnumerator]: `java.net.NetworkInterface` on the JVM and Android, `getifaddrs(3)` on Linux and Apple.
 * A browser cannot see the machine's interfaces and Node has no ICE agent of ours, so js and wasm always answer
 * [InterfaceEnumerationFailure.NoPlatformApi].
 */
@InternalIceApi
public expect fun systemInterfaceEnumerator(): InterfaceEnumerator

/**
 * What tells this platform's monitor to look again: `com.ditchoom:network-monitor` everywhere but on js and wasm. On Android it needs
 * the application's context, which that library picks up at startup; without one the table is read on a timer
 * ([ReactivityDegradation.NoAndroidContext]).
 */
internal expect fun platformInterfaceChangeTrigger(pollInterval: Duration): InterfaceChangeTrigger

/**
 * This platform's production [NetworkMonitor], or a typed reason there is none — one probe of
 * [systemInterfaceEnumerator] decides which, so the answer reflects the machine rather than a compile-time
 * guess. A platform whose *first* read fails ([InterfaceEnumerationFailure.EnumerationFailed]) reports
 * [NetworkMonitorSupport.Unavailable] too; call it again later if you want to retry.
 *
 * Both axes are answered **here**, before the caller has built anything: whether interfaces can be watched
 * at all, and — via [NetworkMonitorSupport.Degraded] — whether anything pushes. The second used to be
 * findable only by inspecting [SystemNetworkMonitor.detection] on a monitor already wired into a session,
 * which is why nobody found it (webrtc#104).
 *
 * [pollInterval] is used **only** where no platform signal exists. It is injected, and the monitor is
 * caller-clocked, so a fixture drives either path in virtual time.
 */
public fun systemNetworkMonitor(pollInterval: Duration = DEFAULT_INTERFACE_POLL_INTERVAL): NetworkMonitorSupport =
    watching(systemInterfaceEnumerator(), platformInterfaceChangeTrigger(pollInterval))

internal fun watching(
    enumerator: InterfaceEnumerator,
    trigger: InterfaceChangeTrigger,
): NetworkMonitorSupport {
    // Constructing the monitor IS the enumeration probe — it reads the table once and publishes it on
    // lastSnapshot, so deciding support costs one enumeration, not two. Deciding *reactivity* costs
    // nothing at all: the trigger already knows, and is asked rather than re-derived.
    val monitor = SystemNetworkMonitor(enumerator, trigger)
    return when (val first = monitor.lastSnapshot.value) {
        is InterfaceSnapshot.Unavailable -> NetworkMonitorSupport.Unavailable(first.reason)
        is InterfaceSnapshot.Enumerated ->
            when (trigger) {
                is InterfaceChangeTrigger.Signalled -> NetworkMonitorSupport.Watching(monitor)
                is InterfaceChangeTrigger.Polled -> NetworkMonitorSupport.Degraded(monitor, trigger.reason)
            }
    }
}

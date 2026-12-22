package com.ditchoom.webrtc.ice

import kotlin.time.Duration

/**
 * This platform's [InterfaceEnumerator] (`expect`/`actual`).
 *
 *  - **jvm / android** — `java.net.NetworkInterface`, up interfaces only.
 *  - **linux / macOS / iOS / watchOS / tvOS (K/N)** — POSIX `getifaddrs(3)`, up-and-running interfaces only.
 *  - **js / wasmJs** — [InterfaceEnumerationFailure.NoPlatformApi], always. A browser cannot enumerate
 *    NICs, and it does not need to: on a browser `peerConnectionSupport()` delegates to the platform
 *    `RTCPeerConnection`, which restarts ICE on a network change itself. Outside a browser the answer is
 *    the same, because neither target can host an ICE agent of ours to restart —
 *    `peerConnectionSupport()` returns `Unavailable` on both, for two *different* reasons: wasmJs has no
 *    raw-UDP actual at all, while js under Node has one and lacks only a blocking raw-ECDH premaster
 *    (webrtc#126).
 *
 *    (This bullet used to justify both with "there is no raw-UDP `AddressedDatagramChannel` actual on
 *    those targets". That is true of wasmJs and **false of js** — `socket-udp` publishes a full jsMain
 *    actual with `bind`/`connect`/`bindMulticast`. The conclusion held; the reason did not.)
 */
public expect fun systemInterfaceEnumerator(): InterfaceEnumerator

/**
 * This platform's [InterfaceChangeTrigger] (`expect`/`actual`) — the *reactivity* half, delegated to
 * `com.ditchoom:network-monitor` and (at the two native leaves) `com.ditchoom:socket`.
 *
 *  - **jvm** — network-monitor's `defaultJvmNetworkMonitor()`: a JDK-21 FFM routing socket where
 *    available (shipped under `META-INF/versions/21`), its polling monitor below that. Either way it
 *    pushes to us, so we never poll.
 *  - **android** — the `ConnectivityManager.NetworkCallback` monitor, and since network-monitor 3.16.0
 *    **with nothing asked of the app**: an androidx.startup initializer captures the application `Context`
 *    before app code runs, so a reactive monitor is buildable out of the box. An app that installed its
 *    own still wins. Only a process where App Startup never ran degrades to
 *    [Polled] — [ReactivityDegradation.NoAndroidContext], which the app can act on.
 *  - **linux / apple (K/N)** — socket core's `NetworkMonitor.default()`: netlink on Linux, `NWPathMonitor`
 *    on Apple. These two stay in socket *core* because they reuse its `LinuxSockets` / `NWHelpers`
 *    cinterop, which `:network-monitor` deliberately stays free of — a known interim, DitchOoM/socket#269
 *    (still open: #270 answered that issue's *mechanism-accessor* ask, not its module-extraction one).
 *  - **js / wasmJs** — [Polled], and moot: the enumerator reports `NoPlatformApi` there anyway.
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
public fun systemNetworkMonitor(pollInterval: Duration = DEFAULT_INTERFACE_POLL_INTERVAL): NetworkMonitorSupport {
    val trigger = platformInterfaceChangeTrigger(pollInterval)
    // Constructing the monitor IS the enumeration probe — it reads the table once and publishes it on
    // lastSnapshot, so deciding support costs one enumeration, not two. Deciding *reactivity* costs
    // nothing at all: the trigger already knows, and is asked rather than re-derived.
    val monitor = SystemNetworkMonitor(systemInterfaceEnumerator(), trigger)
    return when (val first = monitor.lastSnapshot.value) {
        is InterfaceSnapshot.Unavailable -> NetworkMonitorSupport.Unavailable(first.reason)
        is InterfaceSnapshot.Enumerated ->
            when (trigger) {
                is InterfaceChangeTrigger.Signalled -> NetworkMonitorSupport.Watching(monitor)
                is InterfaceChangeTrigger.Polled -> NetworkMonitorSupport.Degraded(monitor, trigger.reason)
            }
    }
}

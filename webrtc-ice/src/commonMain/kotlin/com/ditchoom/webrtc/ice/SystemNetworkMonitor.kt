package com.ditchoom.webrtc.ice

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What wakes a [SystemNetworkMonitor] to re-read the interface table — sealed, so a monitor that claims
 * to be signalled cannot exist without the signal that drives it (the flow and the claim are one value,
 * not two fields that can disagree).
 */
@InternalIceApi
public sealed interface InterfaceChangeTrigger {
    /**
     * A platform network monitor pushes. [signals] is a **cold** flow that registers with the platform
     * on collection and unregisters when the collector is cancelled, so teardown rides structured
     * cancellation rather than a `close()` a caller can forget.
     */
    @InternalIceApi
    public data class Signalled(
        public val signals: Flow<NetworkSignal>,
    ) : InterfaceChangeTrigger

    /**
     * No platform signal on this configuration — re-read the table every [interval]. [reason] says why
     * there is no signal, and travels out to the caller on [NetworkMonitorSupport.Degraded]; carrying it
     * *here* is what makes that possible without a second derivation, since this is the one value that
     * already knows.
     */
    @InternalIceApi
    public data class Polled(
        public val interval: Duration,
        public val reason: ReactivityDegradation,
    ) : InterfaceChangeTrigger
}

/** What a platform's monitor says. */
@InternalIceApi
public sealed interface NetworkSignal {
    /** The addresses may be others now: the table has to be read. */
    @InternalIceApi
    public data object Moved : NetworkSignal

    /** There is a network again, or a better one. The addresses may well be the same ([NetworkImprovements]). */
    @InternalIceApi
    public data object Better : NetworkSignal

    /** The system sends by [network] now ([DefaultNetworks]). */
    @InternalIceApi
    public data class Default(
        public val network: DefaultNetwork,
    ) : NetworkSignal
}

/**
 * Why a [SystemNetworkMonitor] falls back to polling instead of being pushed — a typed reason, reported at
 * **construction** time on [NetworkMonitorSupport.Degraded] rather than left to be discovered afterwards
 * by inspecting [SystemNetworkMonitor.detection].
 *
 * The timing is the point (webrtc#104). Degraded reactivity is not a failure: a 5-second re-read sits
 * comfortably inside RFC 7675's 30-second consent lifetime, so a session still notices and still recovers.
 * But it is materially slower than a `ConnectivityManager` callback, and on Android it is usually
 * *fixable by the app* — and a reason a consumer can only find by interrogating a monitor it has already
 * built and wired up is a reason nobody reads.
 */
public sealed interface ReactivityDegradation {
    /**
     * **Android, and actionable.** No application `Context` has reached socket, so no
     * `ConnectivityManager.NetworkCallback` can be registered and the interface table is re-read on a
     * timer instead.
     *
     * This should be rare: since `com.ditchoom:network-monitor` 3.16.0 an androidx.startup initializer
     * captures the application context before any app code runs, so the ordinary app never sees it.
     * Seeing it means App Startup did not run — the app disabled `androidx.startup.InitializationProvider`
     * in its manifest, or this is a process without ContentProviders. Calling
     * `NetworkMonitor.installAndroidContext(applicationContext)` fixes it, and the next
     * [systemNetworkMonitor] then reports [NetworkMonitorSupport.Watching].
     */
    public data object NoAndroidContext : ReactivityDegradation

    /**
     * Nothing pushes here and nothing the app does will change that. Either the platform has no signal to
     * give — a browser page cannot watch the machine's NICs — or socket resolved a monitor that does not
     * push (its own poller, a constant), in which case our own timer is the simpler equivalent rather than
     * a second timer stacked on socket's. Log it; there is no action behind it.
     */
    public data object NoPlatformSignal : ReactivityDegradation
}

/**
 * How a [SystemNetworkMonitor] learns that the network moved — the answer to *"why did this session not
 * notice my Wi-Fi drop for four seconds?"*, readable from a bug report without opening the source.
 *
 * Deliberately **coarse**, and since socket 3.16.0 that is a *choice* rather than a limit. Socket
 * publishes a sealed `MonitorMechanism` naming what it resolved (`ConnectivityManager` / `NWPathMonitor` /
 * netlink / the JDK-21 FFM routing socket, or its own poller) — since 4.0.0 inside a `MonitorCapability`
 * that pairs it with the ladder rungs that monitor can reach — so we could mirror it, but reading it
 * means **constructing socket's monitor**, and construction is exactly what registers the platform
 * callback. Paying a `NetworkCallback` registration, or an FFM routing socket, merely to describe
 * ourselves would be a side effect charged to every `PeerConnectionConfig` built. So we read the mechanism
 * only where it is free: Android answers from `hasAndroidApplicationContext()`, which constructs nothing.
 *
 * What this type promises is therefore narrow and exact: [PlatformSignalled] means *we* do not poll. It
 * does **not** claim the OS pushes — below JDK 21 and on Windows socket's own poller is what pushes to us,
 * and that is invisible from here by design. Never claiming *signalled* where we are in fact polling is
 * the property that must hold; naming the concrete mechanism is a bonus we decline to buy at that price.
 */
@InternalIceApi
public sealed interface InterfaceChangeDetection {
    /**
     * A platform monitor signals us and **we never poll**. Note this describes *our* side of the seam:
     * socket's monitor is event-driven on Android, Apple and Linux-native, and on the JVM only from JDK
     * 21 (the multi-release FFM routing socket) — below that, and on Windows, socket polls internally and
     * we are signalled by its poller. So this promises "we do not poll", not "the OS pushes"; the latter
     * is socket's to state, and it does not yet expose it.
     */
    @InternalIceApi
    public data object PlatformSignalled : InterfaceChangeDetection

    /** No platform monitor is available here at all — this monitor re-reads every [interval] itself. */
    @InternalIceApi
    public data class Polled(
        public val interval: Duration,
    ) : InterfaceChangeDetection
}

/**
 * Turn a platform network monitor into the cold flow an [InterfaceChangeTrigger.Signalled]
 * carries — **generic over the monitor type**, so this lives in `commonMain` and never names a socket
 * type. That is what keeps the sans-io core dependency-free while every actual below shrinks to three
 * lines: they differ only in which monitor they open and whether they own it.
 *
 * Lifecycle rides structured cancellation: [open] runs on collection, [close] in a `finally`, so
 * cancelling the collector unregisters the platform callback. There is no `close()` for a caller to
 * forget, and the teardown is observable in a fixture.
 *
 * [signals] are the monitor's state flows, already projected by each actual down to the dimension that
 * means *"the set of local addresses may have moved"*. Each is `distinctUntilChanged()`-ed here rather
 * than in the actuals, because that projection is exactly what makes the dedup necessary and it must not
 * be possible to supply one without the other.
 *
 * **Why the projection exists at all.** Socket 4.0.0 collapsed `availability` + `networkId` into one
 * `NetworkState` ladder, which carries a rung we deliberately do *not* react to: the reachability
 * verdict inside `Routable`. On real hardware (Realme RMX3933, API 35) Android grants `INTERNET` about
 * 0.7-1s before `VALIDATED` on **every** reassociation, so `Routable(id, Pending) -> Routable(id,
 * Confirmed)` is a distinct `NetworkState` on the same link with the same addresses. Reacting to it
 * would re-enumerate on every Wi-Fi reassociation for nothing. Under the old two-flow API that window
 * changed neither `availability` nor `networkId`, so projecting the verdict away is what *preserves*
 * the behaviour across the bump rather than changing it. Everything else on the ladder is kept:
 * a rung change (`Offline`/`LinkLocal`/`Routable`) means a route appeared or vanished, and an `id`
 * change means the link itself was replaced — both genuinely move addresses.
 *
 * Each is then `drop(1)`-ed because a `StateFlow` replays its current value to a new collector, and that
 * replay is not a network *change* — without the drop, every collection would re-enumerate immediately
 * and a session would be told its interfaces "changed" the instant it started watching.
 *
 * What the projection leaves out is not lost: [improvements] is the monitor's flow of the changes for the better, whatever they do to the addresses.
 * [defaults] says which network is the default one, first of all the one there is.
 */
internal fun <M> platformMonitorSignals(
    open: suspend () -> M,
    signals: (M) -> List<Flow<Any?>>,
    improvements: (M) -> Flow<Unit> = { emptyFlow() },
    defaults: (M) -> Flow<DefaultNetwork> = { emptyFlow() },
    close: (M) -> Unit,
): Flow<NetworkSignal> =
    flow {
        val monitor = open()
        try {
            val moves = signals(monitor).map { flow -> flow.distinctUntilChanged().drop(1).map { NetworkSignal.Moved } }
            emitAll(
                merge(
                    *moves.toTypedArray(),
                    improvements(monitor).map { NetworkSignal.Better },
                    defaults(monitor).distinctUntilChanged().map { NetworkSignal.Default(it) },
                ),
            )
        } finally {
            close(monitor)
        }
    }

/**
 * The production [NetworkMonitor]: it re-reads [enumerator] whenever [trigger] says the network moved,
 * and emits the interface set when it has actually **changed**.
 *
 * **Push-first.** The trigger is a platform network monitor wherever one exists — socket's
 * `ConnectivityManager` / `NWPathMonitor` / netlink / FFM-routing-socket monitors, consumed through their
 * `StateFlow`s. Polling is the fallback for exactly the configurations with no push path (JDK < 21,
 * Windows, Android with no installed `Context`), and [detection] says which one you got.
 *
 * **Caller-clocked** (standing directive 2): the only time source is `delay` inside the collector's own
 * coroutine — no `Clock.System`, no `Dispatchers.*`, nothing spawned here. The platform callback →
 * `StateFlow` marshalling happens inside socket's own monitor; we only ever *collect*, on the caller's
 * context. So the whole flap-detection behaviour is a deterministic fixture under `runTest`.
 *
 * **A failed probe never emits.** [InterfaceSnapshot.Unavailable] leaves the last successfully read set
 * in place (see [InterfaceSnapshot] for why an empty list would be actively harmful) and is reported on
 * [lastSnapshot] for a caller that wants to log it.
 *
 * [changes] is a **cold** flow that drives its own trigger, so collecting it is what registers with the
 * platform and cancelling it is what unregisters; this is built for the one collector a session has
 * ([IceRestartPolicy.OnNetworkChange] collects it once).
 */
@InternalIceApi
public class SystemNetworkMonitor
    @InternalIceApi
    constructor(
        private val enumerator: InterfaceEnumerator,
        private val trigger: InterfaceChangeTrigger,
        private val coalesceWindow: Duration = DEFAULT_COALESCE_WINDOW,
    ) : NetworkMonitor,
        NetworkImprovements,
        DefaultNetworks {
        // Conflated: N refreshes between two probes are one probe's worth of work, and a refresh that races
        // a signal is never a reason to enumerate twice.
        private val nudges = Channel<Unit>(Channel.CONFLATED)

        private val _lastSnapshot = MutableStateFlow(enumerator.enumerate())

        // The last successfully read set. A StateFlow rather than a plain `var` for its visibility guarantee:
        // refresh() and the collector can sit on different threads, and a torn read here would be a phantom
        // interface change. Nothing observes it — lastSnapshot is the seam a caller reads.
        private val knownInterfaces =
            MutableStateFlow(
                when (val first = _lastSnapshot.value) {
                    is InterfaceSnapshot.Enumerated -> first.interfaces
                    is InterfaceSnapshot.Unavailable -> emptyList()
                },
            )

        /** How this monitor learns the network moved — signalled by the platform, or polled by us. */
        public val detection: InterfaceChangeDetection
            get() =
                when (trigger) {
                    is InterfaceChangeTrigger.Signalled -> InterfaceChangeDetection.PlatformSignalled
                    is InterfaceChangeTrigger.Polled -> InterfaceChangeDetection.Polled(trigger.interval)
                }

        /**
         * The most recent reading, successful or not — the diagnostic seam. A caller that wants to know
         * *why* automatic restarts are quiet reads this; it is a sealed [InterfaceSnapshot], so a failure
         * carries its typed reason rather than being inferred from a suspiciously empty interface list.
         */
        public val lastSnapshot: StateFlow<InterfaceSnapshot> get() = _lastSnapshot

        /**
         * The failure half of [lastSnapshot], as an event stream (webrtc#106) — so a session can report
         * *"automatic restart is running on a stale view"* without a caller polling a `StateFlow` it would
         * have to diff itself.
         *
         * Derived rather than separately maintained, so it cannot drift from what [probe] actually saw.
         * Consecutive identical failures collapse, because the underlying `StateFlow` conflates by equality —
         * which is the behaviour worth having: a `getifaddrs` that fails the same way on every signal is one
         * condition, not a stream of news.
         */
        override val probeFailures: Flow<InterfaceEnumerationFailure> =
            _lastSnapshot.filterIsInstance<InterfaceSnapshot.Unavailable>().map { it.reason }

        private val _improvements = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        override val improvements: Flow<Unit> get() = _improvements

        private val _defaultNetwork = MutableStateFlow<DefaultNetwork>(DefaultNetwork.Untold)

        override val defaultNetwork: Flow<DefaultNetwork> get() = _defaultNetwork

        /** The last **successfully** read interface set — a failed probe leaves the previous one standing. */
        override fun interfaces(): List<LocalInterface> = probe()

        override val changes: Flow<List<LocalInterface>> =
            channelFlow {
                // Seed from what is already known, so the first wakeup reports a *change* rather than
                // re-announcing the set the session was established on.
                var known = knownInterfaces.value
                val wakeups =
                    when (trigger) {
                        is InterfaceChangeTrigger.Signalled -> trigger.signals
                        is InterfaceChangeTrigger.Polled -> ticks(trigger.interval)
                    }
                // Everything that can wake us funnels through the ONE conflated channel — platform signals,
                // poll ticks and refresh() alike. That is what makes coalescing real: a burst of platform
                // callbacks collapses in the channel itself, so it cannot queue up behind the settling window
                // and re-probe once per callback afterwards. (Collecting the signals here, as a child of this
                // flow's scope, is also what ties platform registration and teardown to collection.)
                launch {
                    wakeups.collect {
                        when (it) {
                            NetworkSignal.Moved -> nudges.trySend(Unit)
                            NetworkSignal.Better -> _improvements.tryEmit(Unit)
                            is NetworkSignal.Default -> _defaultNetwork.value = it.network
                        }
                    }
                }
                for (wakeup in nudges) {
                    // Coalesce the burst. One physical event (Wi-Fi→cellular) surfaces as several platform
                    // callbacks — the link goes down, the id changes, addresses settle — and probing on
                    // each would re-enumerate repeatedly and could publish a half-configured interface set as
                    // though it were a network change. Tens of milliseconds: a settling window, never a
                    // polling interval in disguise, and it rides the collector's virtual clock so a fixture
                    // can prove it has not quietly grown into one.
                    delay(coalesceWindow)
                    while (nudges.tryReceive().isSuccess) {
                        // drain whatever else arrived while the burst was settling
                    }
                    val current = probe()
                    if (current != known) {
                        known = current
                        send(current)
                    }
                }
            }

        /**
         * Probe now instead of waiting for the next signal — for a caller that has its own reason to think
         * the network moved. Non-suspending and never blocking; the probe happens on the collector.
         */
        public fun refresh() {
            nudges.trySend(Unit)
        }

        private fun ticks(interval: Duration): Flow<NetworkSignal> =
            flow {
                while (true) {
                    delay(interval)
                    emit(NetworkSignal.Moved)
                }
            }

        private fun probe(): List<LocalInterface> {
            val snapshot = enumerator.enumerate()
            _lastSnapshot.value = snapshot
            return when (snapshot) {
                is InterfaceSnapshot.Enumerated -> {
                    knownInterfaces.value = snapshot.interfaces
                    snapshot.interfaces
                }
                // Keep the last known good set: an unreadable table is not evidence that the interface
                // carrying our selected pair went away.
                is InterfaceSnapshot.Unavailable -> knownInterfaces.value
            }
        }
    }

/**
 * Whether this platform can watch the OS interface table — sealed, so a caller cannot obtain a monitor
 * on a platform that has no interfaces to watch. That is the whole point: an
 * [IceRestartPolicy.OnNetworkChange] built on a monitor that can never fire is indistinguishable, from
 * the app's side, from automatic restarts being switched off, and the app would never learn which.
 *
 * ```
 * val support = systemNetworkMonitor()
 * val policy = when (support) {
 *     is NetworkMonitorSupport.Available   -> IceRestartPolicy.OnNetworkChange(support.monitor)
 *     is NetworkMonitorSupport.Unavailable -> IceRestartPolicy.Manual   // and log support.reason
 * }
 * // Reactivity is a separate axis from support: a Degraded monitor still works, just slower.
 * if (support is NetworkMonitorSupport.Degraded) log("network changes are polled: ${support.reason}")
 * ```
 */
public sealed interface NetworkMonitorSupport {
    /**
     * This platform enumerates interfaces, so [monitor] works and is worth handing to
     * [IceRestartPolicy.OnNetworkChange]. *How fast* it notices is the [Watching] / [Degraded] split —
     * a caller that only needs a monitor matches here and gets either.
     *
     * The two axes are deliberately separate types rather than one flag: "can this platform watch
     * interfaces at all" is answered by the enumerator and is permanent, while "does something push"
     * is answered by the trigger and can change with a `Context` install or a JDK upgrade.
     */
    public sealed interface Available : NetworkMonitorSupport {
        public val monitor: NetworkMonitor
    }

    /** Fully reactive: a platform signal drives [monitor] and it never polls. */
    public class Watching(
        override val monitor: NetworkMonitor,
    ) : Available {
        override fun equals(other: Any?): Boolean = other is Watching && other.monitor == monitor

        override fun hashCode(): Int = monitor.hashCode()

        override fun toString(): String = "Watching(monitor=$monitor)"
    }

    /**
     * [monitor] works, but nothing pushes to it here, so it re-reads the interface table on a timer. The
     * typed [reason] says why — and on Android usually what to do about it.
     *
     * **Slower is not off:** this monitor is still the right one to pass to
     * [IceRestartPolicy.OnNetworkChange]. The interval is deliberately not duplicated onto this state;
     * [SystemNetworkMonitor.detection] carries it, and is the single place it is stated.
     */
    public class Degraded(
        override val monitor: NetworkMonitor,
        public val reason: ReactivityDegradation,
    ) : Available {
        override fun equals(other: Any?): Boolean = other is Degraded && other.monitor == monitor && other.reason == reason

        override fun hashCode(): Int = listOf(monitor, reason).hashCode()

        override fun toString(): String = "Degraded(monitor=$monitor, reason=$reason)"
    }

    /** This platform cannot watch interfaces — see the typed [reason]. Automatic restart is off. */
    public class Unavailable(
        public val reason: InterfaceEnumerationFailure,
    ) : NetworkMonitorSupport {
        override fun equals(other: Any?): Boolean = other is Unavailable && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Unavailable(reason=$reason)"
    }
}

/**
 * Settling window after a platform signal, before the table is re-read. One physical network change
 * surfaces as a burst of callbacks; this collapses them into a single enumeration. Tens of milliseconds
 * — long enough to absorb a burst, far too short to be a polling interval in disguise.
 */
@InternalIceApi
public val DEFAULT_COALESCE_WINDOW: Duration = 20.milliseconds

/**
 * Interface re-read cadence for the **fallback** path only — the configurations with no platform signal
 * (JDK < 21, Windows, Android with no installed `Context`). Comfortably inside RFC 7675's 30-second
 * consent lifetime, so a flip is noticed while the old path is still nominally alive. Where a signal
 * exists this is unused, and detection latency is the platform's rather than this number's.
 */
@InternalIceApi
public val DEFAULT_INTERFACE_POLL_INTERVAL: Duration = 5.seconds

/**
 * A [LocalInterface] from an address as a platform writes it, or null for one that cannot be read: an odd interface costs that
 * interface and no other. The zone of a link-local address (`%eth0`, RFC 4007) is dropped, because a candidate never has one.
 */
internal fun localInterfaceOrNull(
    networkId: NetworkId,
    ip: String,
): LocalInterface? = transportAddressOrNull(ip.substringBefore('%'), 0)?.let { LocalInterface(networkId, it) }

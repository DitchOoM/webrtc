package com.ditchoom.webrtc.ice

import com.ditchoom.network.BlockReason
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What counts as *"the network moved"* under socket 4.0.0's [NetworkState] ladder.
 *
 * This exists because the bump from `availability` + `networkId` to one state flow is not a pure
 * rename: the ladder carries a rung the old pair did not, the reachability verdict inside
 * `Routable`, and Android publishes a transition on it during **every** Wi-Fi reassociation
 * (`INTERNET` lands ~0.7-1s before `VALIDATED`; measured on a Realme RMX3933, 3/3 reassociations).
 * Forwarding that as an interface change would re-enumerate on a link whose addresses did not move.
 *
 * The suppression is only safe if it is *narrow*, so both halves are asserted: the verdict is erased,
 * and everything that genuinely relocates addresses still gets through.
 *
 * [a_link_change_survives_the_erasure] is the
 * assertion `DeviceFlapReplayTest` measurably cannot make: the captured handset timeline passes through
 * `Offline` between every reassociation, so it contains no direct link → link edge to discriminate on.
 */
class LinkTopologyTest {
    private val wifi = NetworkId.Link(NetworkKind.Wifi, handle = 100L)
    private val cell = NetworkId.Link(NetworkKind.Cellular, handle = 200L)

    /** The whole point: a validation window is not a network change. */
    @Test
    fun the_reachability_verdict_is_erased() {
        val pending = NetworkState.Routable(wifi, InternetAccess.Observed.Pending)
        val confirmed = NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed)

        assertEquals(
            pending.linkTopology(),
            confirmed.linkTopology(),
            "Pending -> Confirmed on the same link is Android's ~1s validation window. Treating it as a " +
                "network change re-enumerates on every Wi-Fi reassociation, for addresses that did not move.",
        )
    }

    /** …and every other verdict, so the erasure is not accidentally Pending-specific. */
    @Test
    fun every_verdict_on_one_link_collapses_to_one_key() {
        val keys =
            listOf(
                InternetAccess.Unobserved,
                InternetAccess.Observed.Confirmed,
                InternetAccess.Observed.Pending,
                InternetAccess.Observed.Limited,
                InternetAccess.Observed.Blocked(BlockReason.CaptivePortal),
                InternetAccess.Observed.Blocked(BlockReason.Suspended),
            ).map { NetworkState.Routable(wifi, it).linkTopology() }.toSet()

        assertEquals(1, keys.size, "the verdict must not survive into the key at all: $keys")
    }

    /**
     * `Blocked` is the verdict most likely to be mistaken for a network change, and socket 4.2.0
     * (DitchOoM/socket#286) widened what reaches it: Android's **per-UID**
     * `NetworkCallback.onBlockedStatusChanged` — Data Saver, background restriction — now folds into
     * [BlockReason.Suspended] alongside the network-wide `!NET_CAPABILITY_NOT_SUSPENDED`. The link stays
     * `INTERNET|VALIDATED` and its addresses do not move; only *this app's* traffic stops.
     *
     * Restarting ICE on that would be doubly wrong: the restart cannot succeed (the app is the thing
     * being blocked) and the addresses it would re-gather are the ones it already has. What prevents it
     * is not a transience predicate — this repo reads neither `isTransient` nor [BlockReason] anywhere —
     * but [linkTopology]'s blanket erasure of the whole `InternetAccess` field, which makes the per-UID
     * verdict structurally invisible. That is a *stronger* guarantee than a predicate, and this pins it
     * so a future narrowing of the erasure cannot quietly let a per-UID block through.
     */
    @Test
    fun a_per_uid_block_is_not_a_network_change() {
        val running = NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed)
        val blockedForThisApp = NetworkState.Routable(wifi, InternetAccess.Observed.Blocked(BlockReason.Suspended))

        assertEquals(
            running.linkTopology(),
            blockedForThisApp.linkTopology(),
            "Data Saver blocking this UID leaves the link and its addresses untouched. Treating it as a " +
                "network change restarts ICE on a path that cannot come back until the app is unblocked.",
        )
    }

    /** A different link is a different network, verdict notwithstanding — Wi-Fi→cellular must survive. */
    @Test
    fun a_link_change_survives_the_erasure() {
        assertNotEquals(
            NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed).linkTopology(),
            NetworkState.Routable(cell, InternetAccess.Observed.Confirmed).linkTopology(),
            "Wi-Fi to cellular is the canonical case the whole reactive path exists for.",
        )
    }

    /** A rung change means a route appeared or vanished — a DHCP lease landing moves addresses. */
    @Test
    fun a_rung_change_survives_the_erasure() {
        assertNotEquals(
            NetworkState.LinkLocal(wifi).linkTopology(),
            NetworkState.Routable(wifi, InternetAccess.Unobserved).linkTopology(),
            "LinkLocal -> Routable is a default route appearing; the address set moves with it.",
        )
        assertNotEquals(
            NetworkState.Offline.linkTopology(),
            NetworkState.Unknown.linkTopology(),
            "'no link' and 'not yet determined' are different answers and must not merge.",
        )
    }

    /**
     * The erasure in the pipeline it actually runs in. [platformMonitorSignals] applies
     * `distinctUntilChanged().drop(1)`, and this asserts the composition end-to-end rather than the
     * projection alone — the `drop(1)` and the dedup interact, and getting their order wrong would
     * swallow the first real change instead of the seed.
     */
    @Test
    fun the_signal_flow_forwards_link_changes_and_swallows_validation_windows() =
        runTest {
            val state = MutableStateFlow<NetworkState>(NetworkState.Unknown)
            val monitor = FakeMonitor(state)
            var signals = 0

            val collector =
                launch {
                    platformMonitorSignals(
                        open = { monitor },
                        signals = { m -> listOf(m.state.map { it.linkTopology() }) },
                        close = { },
                    ).collect { signals++ }
                }
            runCurrent()
            assertEquals(0, signals, "the replayed seed is not a change")

            // Wi-Fi arrives, still validating. One genuine change.
            state.value = NetworkState.Routable(wifi, InternetAccess.Observed.Pending)
            runCurrent()
            assertEquals(1, signals, "a link appearing must signal")

            // Validation completes ~1s later. Same link, same addresses, no signal.
            state.value = NetworkState.Routable(wifi, InternetAccess.Observed.Confirmed)
            runCurrent()
            assertEquals(
                1,
                signals,
                "the validation window signalled a network change. On Android this fires on every " +
                    "reassociation, so an IceRestartPolicy.OnNetworkChange would restart a healthy session.",
            )

            // Handover to cellular. A real change again.
            state.value = NetworkState.Routable(cell, InternetAccess.Observed.Pending)
            runCurrent()
            assertEquals(2, signals, "Wi-Fi to cellular must signal")

            collector.cancel()
        }

    /** Mobile service goes and returns: the address stays, so the topology does not move, and it is a sign all the same. */
    @Test
    fun service_that_returns_is_an_improvement_and_no_move() =
        runTest {
            val state = MutableStateFlow<NetworkState>(NetworkState.Routable(cell, InternetAccess.Observed.Confirmed))
            val signals = mutableListOf<NetworkSignal>()
            backgroundScope.launch {
                platformMonitorSignals(
                    open = { FakeMonitor(state) },
                    signals = { m -> listOf(m.state.map { it.linkTopology() }) },
                    improvements = { m -> m.state.improvements() },
                    close = { },
                ).collect { signals += it }
            }
            runCurrent()
            state.value = NetworkState.Routable(cell, InternetAccess.Observed.Blocked(BlockReason.Suspended))
            runCurrent()
            assertEquals(emptyList(), signals, "that it goes is no good news")
            state.value = NetworkState.Routable(cell, InternetAccess.Observed.Confirmed)
            runCurrent()
            assertEquals(listOf<NetworkSignal>(NetworkSignal.Better), signals)
        }

    @Test
    fun what_is_better_than_what() {
        fun on(
            id: NetworkId,
            internet: InternetAccess,
        ) = NetworkState.Routable(id, internet)
        val suspended = InternetAccess.Observed.Blocked(BlockReason.Suspended)
        val pending = InternetAccess.Observed.Pending
        val confirmed = InternetAccess.Observed.Confirmed
        val better =
            listOf(
                NetworkState.Offline to on(wifi, pending),
                NetworkState.Offline to on(wifi, InternetAccess.Unobserved),
                NetworkState.LinkLocal(wifi) to on(wifi, pending),
                on(cell, suspended) to on(cell, confirmed),
                on(cell, suspended) to on(cell, pending),
                on(cell, InternetAccess.Observed.Limited) to on(cell, confirmed),
                on(wifi, pending) to on(wifi, confirmed),
                on(wifi, confirmed) to on(cell, confirmed),
            )
        for ((before, after) in better) assertTrue(after.isBetterThan(before), "$before, then $after")
        val not =
            listOf(
                NetworkState.Unknown to on(wifi, confirmed),
                NetworkState.Unknown to NetworkState.Offline,
                NetworkState.Offline to NetworkState.LinkLocal(wifi),
                NetworkState.Offline to on(cell, suspended),
                on(wifi, confirmed) to on(cell, suspended),
                on(wifi, confirmed) to on(wifi, pending),
                on(cell, confirmed) to on(cell, suspended),
                on(cell, confirmed) to NetworkState.Offline,
                on(cell, confirmed) to on(cell, confirmed),
            )
        for ((before, after) in not) assertFalse(after.isBetterThan(before), "$before, then $after")
    }
}

/** A [NetworkMonitor] whose state the test drives directly — no platform, no callbacks, virtual time. */
private class FakeMonitor(
    override val state: StateFlow<NetworkState>,
) : NetworkMonitor {
    override val capability =
        MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteAndInternet)

    override fun close() = Unit
}

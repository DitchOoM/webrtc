package com.ditchoom.webrtc.ice

import com.ditchoom.network.MonitorMechanism
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

/** What a session has to look at the host again for, as far as [monitor] tells it. */
internal fun signalsOf(monitor: SocketNetworkMonitor): List<Flow<Any?>> =
    listOf(monitor.state.map { it.linkTopology() }, monitor.linkAddresses)

/**
 * As [signalsOf], and also each time the system said anything at all: on a desktop a VPN may come up without a word that another network is the default one now,
 * and only a new reading finds that the system sends from another address. [device] is asked, and [seen] is what of it the application allows.
 */
internal fun triggerOfAllThatIsSaid(
    device: SocketNetworkMonitor,
    seen: SocketNetworkMonitor,
): InterfaceChangeTrigger =
    InterfaceChangeTrigger.Signalled(
        platformMonitorSignals(
            open = { seen },
            signals = { signalsOf(it) + device.anyWord() },
            improvements = { it.state.improvements() },
            defaults = { it.defaultNetworks() },
            close = {},
        ),
    )

/** One that looks by itself every few seconds says nothing when it found nothing new, so it is looked again as often. */
private fun SocketNetworkMonitor.anyWord(): Flow<Any?> =
    when (val how = capability.mechanism) {
        is MonitorMechanism.Polled ->
            flow {
                var times = 0L
                while (true) {
                    emit(times++)
                    delay(how.interval)
                }
            }
        MonitorMechanism.PlatformSignalled, MonitorMechanism.Static, MonitorMechanism.Unknown -> observationCount
    }

@file:OptIn(InternalSocketApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.network.AddressOwner
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.NetworkState
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.network.AddressUse
import com.ditchoom.transport.network.AllowedRoutes
import com.ditchoom.transport.network.BindingPlatform
import com.ditchoom.transport.network.SystemSources
import com.ditchoom.transport.network.bindingPlatform
import com.ditchoom.transport.network.holderOf
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.address.IpAddress as SocketIpAddress
import com.ditchoom.network.NetworkId as SystemNetworkId
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor
import com.ditchoom.transport.NetworkRefusal as SystemRefusal

/**
 * Which addresses of this host a connection may stand on, and what a socket there is bound to: the one place that is asked, by what gathers, by what watches
 * the host and by every socket. The rule is socket's [AllowedRoutes], as for QUIC.
 *
 * What is bound: a system with one table of routes for each network (Android) sends what a socket writes by the default network's, whatever address the socket
 * has. When the default moves, a socket that is bound to an address alone loses the way it had, although its network still works. One that is bound to its
 * network keeps it.
 */
@InternalIceApi
public class HostAddresses internal constructor(
    private val host: HostMonitor,
    allowed: AllowedNetworks = AllowedNetworks.All,
    around: AroundVpn = WEBRTC_AROUND_VPN,
    private val platform: BindingPlatform = bindingPlatform,
    /** It makes two sockets and closes them, and sends nothing. */
    private val sourcesNow: () -> SystemSources = ::systemSources,
) {
    private val device: SocketNetworkMonitor = host.monitor
    private val routes = AllowedRoutes(allowed, around, NOBODY_YET, device, platform)

    /** What the system sent from when it was asked last, and the state of the networks it was asked in: another network has other addresses. */
    private class Sources(
        val are: SystemSources,
        val under: NetworkState,
    )

    private val sources = AtomicReference(Sources(SystemSources.Untold, NetworkState.Unknown))

    /** A monitor that names the networks' addresses has said it all (Android, Apple). One that does not leaves the question what the system sends from. */
    private val isSaid: Boolean get() = device.linkAddresses.value != LinkAddresses.NotReported

    /**
     * Whether a socket may stand on [address] and the peer be told of it, and what it is bound to. It does not wait. What the system sends from is asked again
     * once after each change of network, here, because not every connection has somebody who reads the interfaces after one.
     */
    internal fun at(address: IpAddress): AddressUse {
        if (!isSaid && sourcesNowKnown() is SystemSources.Untold) askSources()
        return routes.at(address.asSystems(), sourcesNowKnown())
    }

    /** An answer is about the network it was asked on. */
    private fun sourcesNowKnown(): SystemSources {
        val asked = sources.load()
        return if (asked.under.isOn(device.state.value)) asked.are else SystemSources.Untold
    }

    /** [at] for a socket that is about to be opened there. The system's own route may have come after its word about the network. */
    internal fun toOpen(address: IpAddress): AddressUse {
        if (!isSaid) askSources()
        return at(address)
    }

    /**
     * Which network has [address], for whoever compares two of them. It does not wait. Android says it, because a network has a second interface there for the
     * IPv4 address it lends to its applications; elsewhere every interface of [interfaces] is a network of its own.
     */
    internal fun networkOf(
        address: IpAddress,
        interfaces: List<LocalInterface>,
    ): AddressNetwork {
        if (platform != BindingPlatform.Android) return interfaces.networkOf(address)
        val owner = device.linkAddresses.value.holderOf(address.asSystems())
        if (owner == AddressOwner.NotReported) return interfaces.networkOf(address)
        val id = (owner as? AddressOwner.Link)?.id as? SystemNetworkId.Link ?: return AddressNetwork.NotKnown
        return AddressNetwork.Is(id.asOurs())
    }

    /** What [at] depends on, as one object that is another one after each change. */
    private class Heard(
        val state: Any,
        val links: Any,
        val sources: Any,
    )

    private val lastHeard = AtomicReference(Heard(Unit, Unit, Unit))

    /** See [LoopNetwork.heard]. */
    internal val heard: Any
        get() {
            val before = lastHeard.load()
            val state = device.state.value
            val links = device.linkAddresses.value
            val from = sources.load()
            if (before.state === state && before.links === links && before.sources === from) return before
            return Heard(state, links, from).also { lastHeard.store(it) }
        }

    /** What a reading of the host's interfaces leaves, and what it does not. */
    internal sealed interface Reading {
        class Read(
            val allowed: List<LocalInterface>,
            val refused: Map<IpAddress, NetworkRefusal>,
        ) : Reading

        class Unavailable(
            val snapshot: InterfaceSnapshot.Unavailable,
        ) : Reading
    }

    /** Reads [table] and asks the system what it sends from. Not for a main thread. */
    internal fun read(table: InterfaceEnumerator): Reading =
        when (val snapshot = table.enumerate()) {
            is InterfaceSnapshot.Unavailable -> Reading.Unavailable(snapshot)
            is InterfaceSnapshot.Enumerated -> {
                askSources()
                val refused = LinkedHashMap<IpAddress, NetworkRefusal>()
                for (has in snapshot.interfaces) {
                    val use = at(has.address.ip)
                    if (use is AddressUse.Not) refused[has.address.ip] = use.refusal()
                }
                Reading.Read(snapshot.interfaces.filter { it.address.ip !in refused }, refused)
            }
        }

    /** [table] without what may not be used. */
    internal fun among(table: InterfaceEnumerator): InterfaceEnumerator =
        InterfaceEnumerator {
            when (val reading = read(table)) {
                is Reading.Unavailable -> reading.snapshot
                is Reading.Read -> InterfaceSnapshot.Enumerated(reading.allowed)
            }
        }

    private fun askSources() {
        val state = device.state.value
        val are = sourcesNow()
        val before = sources.load()
        if (before.are != are || !before.under.isOn(state)) sources.store(Sources(are, state))
    }

    /** Waits until the system has said what it is on. Right after the process has started it has not, and no address could be placed. */
    internal suspend fun awaitWord() {
        if (host is HostMonitor.Of) withTimeoutOrNull(UNTIL_WORD) { routes.heard() }
    }

    /** What [com.ditchoom.webrtc.ice.NetworkMonitor] a session watches: the addresses it may use, and the networks it may use. Not for a main thread. */
    public fun watch(): NetworkMonitorSupport = watching(among(systemInterfaceEnumerator()), host.trigger(routes.monitor))

    /** Gives the system's monitor back. */
    public fun close(): Unit = host.close()

    @InternalIceApi
    public companion object {
        /** Those of this host, by the application's choice. It registers with the system, so it is not for a main thread. */
        public fun ofTheSystem(
            allowed: AllowedNetworks = AllowedNetworks.All,
            around: AroundVpn = WEBRTC_AROUND_VPN,
        ): HostAddresses = HostAddresses(openHostMonitor(), allowed, around).also { it.askSources() }

        /** The rule asks who is dialed for its message alone, and gathering dials nobody. */
        private val NOBODY_YET = Dialed.Target(Dial("0.0.0.0", FAR_PORT))

        /** A system answers within milliseconds. One that does not leaves the addresses it sends from. */
        private val UNTIL_WORD = 1.seconds
    }
}

private fun NetworkState.isOn(other: NetworkState): Boolean = linkTopology() == other.linkTopology()

internal fun AddressUse.Not.refusal(): NetworkRefusal =
    when (failure.why) {
        SystemRefusal.BesideVpn -> NetworkRefusal.BesideVpn
        else -> NetworkRefusal.NetworkNotAllowed
    }

/** This system's word on its networks. */
internal sealed interface HostMonitor {
    val monitor: SocketNetworkMonitor

    /** What has a session look at the host again; [seen] is [monitor] by the application's choice. */
    fun trigger(seen: SocketNetworkMonitor): InterfaceChangeTrigger

    fun close()

    class Of(
        override val monitor: SocketNetworkMonitor,
        private val closing: () -> Unit,
        private val triggerOf: (seen: SocketNetworkMonitor) -> InterfaceChangeTrigger,
    ) : HostMonitor {
        override fun trigger(seen: SocketNetworkMonitor): InterfaceChangeTrigger = triggerOf(seen)

        override fun close() = closing()
    }

    /** Nobody tells anything ([why]). */
    class None(
        private val why: ReactivityDegradation,
    ) : HostMonitor {
        override val monitor: SocketNetworkMonitor get() = Silent

        override fun trigger(seen: SocketNetworkMonitor): InterfaceChangeTrigger =
            InterfaceChangeTrigger.Polled(DEFAULT_INTERFACE_POLL_INTERVAL, why)

        override fun close() = Unit
    }
}

private object Silent : SocketNetworkMonitor {
    override val state = kotlinx.coroutines.flow.MutableStateFlow<NetworkState>(NetworkState.Unknown)

    override fun close() = Unit
}

/** Opens this platform's monitor. */
internal expect fun openHostMonitor(): HostMonitor

/** Which of its addresses this system would send from, over IPv4 and over IPv6, to somebody far away. It sends nothing. */
internal expect fun systemSources(): SystemSources

/** From what each family answered, `null` where the system knows no way. */
internal fun sourcesOf(vararg found: SocketIpAddress?): SystemSources {
    val are = found.filterNotNull().toSet()
    return if (are.isEmpty()) SystemSources.None else SystemSources.Are(are)
}

/** Addresses for documentation (RFC 5737, RFC 3849): the system's own routes for the rest of the world lead there, and nobody has them. */
internal const val FAR_V4: String = "192.0.2.1"
internal const val FAR_V6: String = "2001:db8::1"

/** Any port: a route goes by the address. */
internal const val FAR_PORT: Int = 9

@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.InterfaceKind
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.network.AddressUse
import com.ditchoom.transport.network.BindingPlatform
import com.ditchoom.transport.network.SystemSources
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.ditchoom.network.NetworkId as SystemNetworkId
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor

/** Which of a host's addresses are gathered on and watched, on a system that names the networks and on one that does not. */
class HostAddressesTest {
    private fun ip(text: String): IpAddress = IpAddress.V4(text.split('.').fold(0u) { all, part -> (all shl 8) or part.toUInt() })

    private fun on(
        name: String,
        text: String,
    ) = LocalInterface(NetworkId(name), TransportAddress(ip(text), 0u))

    private val loopback = on("lo0", "127.0.0.1")
    private val wifi = on("en0", "192.0.2.4")
    private val cable = on("en7", "198.51.100.4")
    private val tunnel = on("utun3", "10.8.0.2")

    /** A computer: what it has, what it sends from, and what its monitor says. */
    private inner class Computer(
        test: TestScope,
        first: NetworkKind,
        polled: Boolean = false,
    ) {
        var has = listOf(loopback, wifi, cable)
        var sends: SystemSources = from(wifi)
        val state = MutableStateFlow<NetworkState>(up(first))
        val said = MutableStateFlow(0L)

        private val monitor =
            object : SocketNetworkMonitor {
                override val state = this@Computer.state
                override val linkAddresses = MutableStateFlow<LinkAddresses>(LinkAddresses.NotReported)
                override val observationCount = said
                override val capability =
                    MonitorCapability(
                        if (polled) MonitorMechanism.Polled(DEFAULT_INTERFACE_POLL_INTERVAL) else MonitorMechanism.PlatformSignalled,
                        ReachResolution.LinkOnly,
                    )

                override fun close() = Unit
            }
        val table = InterfaceEnumerator { InterfaceSnapshot.Enumerated(has) }

        fun addresses(
            allowed: AllowedNetworks = AllowedNetworks.All,
            around: AroundVpn = AroundVpn.Never,
        ) = HostAddresses(
            HostMonitor.Of(monitor, {}) { seen -> triggerOfAllThatIsSaid(monitor, seen) },
            allowed,
            around,
            BindingPlatform.None,
        ) { sends }

        /** What a session hears while [test] goes on. */
        val heard = ArrayList<List<LocalInterface>>()
        private val scope = test.backgroundScope

        fun watched(by: HostAddresses): SystemNetworkMonitor =
            SystemNetworkMonitor(by.among(table), triggerOfAllThatIsSaid(monitor, monitor)).also { watch ->
                scope.launch { watch.changes.collect { heard += it } }
            }
    }

    private fun up(kind: NetworkKind) = NetworkState.Routable(SystemNetworkId.Link(kind, 7), InternetAccess.Unobserved)

    private fun from(vararg has: LocalInterface): SystemSources = sourcesOf(*has.map { it.address.ip.asSystems() }.toTypedArray())

    private fun HostAddresses.read(computer: Computer) = assertIs<HostAddresses.Reading.Read>(read(computer.table))

    /** The JVM calls every network by its interface's name alone, and any of them may be a tunnel. The address that the system sends from is none beside it. */
    @Test
    fun whereAVpnCannotBeToldOnlyTheSystemsOwnAddressIsUsed() =
        runTest {
            val computer = Computer(this, NetworkKind.Other("en0"))
            val left = computer.addresses().read(computer)
            assertEquals(listOf(loopback, wifi), left.allowed)
            assertEquals(mapOf<IpAddress, NetworkRefusal>(cable.address.ip to NetworkRefusal.BesideVpn), left.refused)
            assertEquals(computer.has, computer.addresses(around = AroundVpn.Allowed).read(computer).allowed)
        }

    /**
     * An application that gathers by a policy of its own, or whose connections do not watch the host (a server's), never reads the interfaces here. The first
     * word of the monitor, and each later change, must not leave it with an answer about the network before.
     */
    @Test
    fun aChangeOfNetworkIsAskedAboutAlsoWhereNobodyReadsTheInterfaces() =
        runTest {
            val computer = Computer(this, NetworkKind.Other("en0"))
            val named = computer.state.value
            computer.state.value = NetworkState.Unknown
            val addresses = computer.addresses()

            fun used() = listOf(wifi, cable, tunnel).filter { addresses.at(it.address.ip) is AddressUse.With }
            assertEquals(listOf(wifi), used())
            computer.state.value = named
            assertEquals(listOf(wifi), used())
            computer.sends = from(cable)
            computer.state.value = up(NetworkKind.Other("en7"))
            assertEquals(listOf(cable), used())
            computer.sends = from(tunnel)
            computer.state.value = up(NetworkKind.Vpn())
            assertEquals(listOf(tunnel), used())
        }

    /** Its own route came after the word about the network: whoever opens a socket now goes by what is so now. */
    @Test
    fun aSocketIsOpenedByWhatTheSystemSendsFromAtThatMoment() =
        runTest {
            val computer = Computer(this, NetworkKind.Other("en0"))
            val addresses = computer.addresses()
            assertIs<AddressUse.With>(addresses.toOpen(wifi.address.ip))
            computer.sends = from(cable)
            assertIs<AddressUse.With>(addresses.toOpen(cable.address.ip))
            assertIs<AddressUse.Not>(addresses.toOpen(wifi.address.ip))
        }

    /** Its monitor names Wi-Fi and cable, so without a VPN there is no question. With one, the tunnel's own address is left. */
    @Test
    fun whereItCanBeToldEveryAddressIsUsedUntilThereIsOne() =
        runTest {
            val computer = Computer(this, NetworkKind.Wifi)
            val addresses = computer.addresses()
            assertEquals(computer.has, addresses.read(computer).allowed)
            computer.has += tunnel
            computer.sends = from(tunnel)
            computer.state.value = up(NetworkKind.Vpn())
            assertEquals(listOf(loopback, tunnel), addresses.read(computer).allowed)
        }

    /** A session that watches the host is told that the addresses beside the VPN are gone, and that they are back. */
    @Test
    fun aVpnThatComesAndGoesIsHeardAsAddressesThatDo() =
        runTest {
            val computer = Computer(this, NetworkKind.Wifi)
            val watch = computer.watched(computer.addresses())
            assertEquals(computer.has, watch.interfaces())
            delay(100)
            computer.has += tunnel
            computer.sends = from(tunnel)
            computer.state.value = up(NetworkKind.Vpn())
            delay(1_000)
            computer.has -= tunnel
            computer.sends = from(wifi)
            computer.state.value = up(NetworkKind.Wifi)
            delay(1_000)
            assertEquals(listOf(listOf(loopback, tunnel), listOf(loopback, wifi, cable)), computer.heard)
        }

    /** On a desktop the JVM goes on naming the network it named before: only that the system said something, or that time has passed, is a reason to look. */
    @Test
    fun aVpnThatTheMonitorDoesNotNoticeIsFoundByLookingAgain() =
        runTest {
            for (polled in listOf(false, true)) {
                val computer = Computer(this, NetworkKind.Other("en0"), polled)
                computer.watched(computer.addresses()).interfaces()
                delay(100)
                computer.has += tunnel
                computer.sends = from(tunnel)
                if (!polled) computer.said.value++
                delay(6_000)
                assertEquals(listOf(listOf(loopback, tunnel)), computer.heard, "polled: $polled")
            }
        }

    @Test
    fun onlyTheNetworksTheApplicationAllowsAreUsed() =
        runTest {
            val computer = Computer(this, NetworkKind.Wifi)
            val noMobile = computer.addresses(AllowedNetworks.only(InterfaceKind.Wifi), AroundVpn.Allowed).read(computer)
            assertEquals(listOf(loopback, wifi), noMobile.allowed)
            assertEquals<NetworkRefusal?>(NetworkRefusal.NetworkNotAllowed, noMobile.refused[cable.address.ip])
            assertEquals(listOf(loopback), computer.addresses(AllowedNetworks.only(InterfaceKind.Cellular)).read(computer).allowed)
        }

    /** What it left out it says, with the reason, and no server is asked from there: the plan has no end on it. */
    @Test
    fun gatheringNamesEachAddressItLeavesOut() =
        runTest {
            val computer = Computer(this, NetworkKind.Other("en0"))
            val notices = ArrayList<IceGatheringNotice>()
            val plan = systemIceGathering(lazyOf(computer.addresses()), enumerator = computer.table) { notices += it }.plan()
            assertEquals(listOf(wifi.address), plan.hosts)
            val left = assertIs<IceGatheringNotice.AddressUnusable>(notices.single())
            assertEquals(cable.address.ip to NetworkRefusal.BesideVpn, left.address.ip to left.why)
            val later = assertIs<NewAddresses.GetAnEnd>(plan.newAddresses)
            assertEquals(listOf(true, false), listOf(wifi, cable).map { later.isWanted(it.address.ip) })
        }

    /** A process that has just begun has not been told of any network. */
    @Test
    fun gatheringWaitsForTheSystemsFirstWord() =
        runTest {
            val computer = Computer(this, NetworkKind.Wifi)
            computer.state.value = NetworkState.Unknown
            backgroundScope.launch {
                computer.state.subscriptionCount.first { it > 0 } // it speaks to whoever listens
                computer.state.value = up(NetworkKind.Wifi)
            }
            val plan = systemIceGathering(lazyOf(computer.addresses()), enumerator = computer.table).plan()
            assertEquals(listOf(wifi.address, cable.address), plan.hosts)
        }

    /** The loop reads it at every flush, and weighs its ends only when it is another one. */
    @Test
    fun whatWasHeardIsTheSameObjectUntilThereIsNews() =
        runTest {
            val computer = Computer(this, NetworkKind.Wifi)
            val addresses = computer.addresses()
            addresses.read(computer)
            val before = addresses.heard
            addresses.read(computer)
            assertSame(before, addresses.heard)
            computer.state.value = up(NetworkKind.Vpn())
            assertNotSame(before, addresses.heard)
        }

    /** This system itself. */
    @Test
    fun theSystemSendsFromAnAddressItHas() {
        val has =
            assertIs<InterfaceSnapshot.Enumerated>(
                systemInterfaceEnumerator().enumerate(),
            ).interfaces.map { it.address.ip.asSystems() }
        when (val sources = systemSources()) {
            SystemSources.Untold -> error("it was asked")
            SystemSources.None -> Unit // a host on no network
            is SystemSources.Are -> assertTrue(has.containsAll(sources.addresses), "$sources of $has")
        }
    }
}

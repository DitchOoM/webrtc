@file:OptIn(InternalDatagramLoopApi::class, InternalLinkLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.Via
import com.ditchoom.udp.GroupChange
import com.ditchoom.udp.GroupSource
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkGroups
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Names over this host's own multicast groups on port 5353, beside whatever answers there already. */
class MdnsOverRealUdpTest {
    private val factory = networkBuffer()

    /** The loopback interface alone, so that nothing a test says leaves this host and no network decides what it hears. */
    private val loopback =
        InterfaceEnumerator {
            val all = assertIs<InterfaceSnapshot.Enumerated>(systemInterfaceEnumerator().enumerate()).interfaces
            val id = all.first { it.address.ip.isLoopback }.networkId
            InterfaceSnapshot.Enumerated(all.filter { it.networkId == id })
        }

    private val networks = ArrayList<UdpIceNetwork>()

    @AfterTest
    fun endTheNetworksThreads() = networks.forEach { it.close() }

    private fun network(enumerator: InterfaceEnumerator = loopback) =
        UdpIceNetwork(lazy { loopsOfThisHost(factory) }, enumerator = enumerator).also { networks += it }

    private fun CoroutineScope.endpoint(family: IpFamily) =
        MdnsEndpoint(
            this,
            network(),
            listOf(family),
            factory,
            Duration.INFINITE, // a name that is not heard hangs, and only then does the watchdog matter
        )

    /** [a] names [address], and [b] finds it. */
    private fun named(
        family: IpFamily,
        address: IpAddress,
        then: suspend (a: MdnsEndpoint, b: MdnsEndpoint, name: MdnsHostName) -> Unit,
    ) = runBlocking(Dispatchers.Default) {
        withTimeout(WATCHDOG) {
            val a = endpoint(family)
            val b = endpoint(family)
            then(a, b, assertIs<MdnsAdvertisement.Advertised>(a.advertise(address)).name)
            a.close()
            b.close()
        }
    }

    @Test
    fun oneEndpointFindsTheNameAnotherGaveItsAddressOverTheIpv4Group() {
        val address = IpAddress.V4(0x0A000001u)
        named(IpFamily.V4, address) { a, b, name ->
            assertEquals(MdnsResolution.Resolved(address), b.resolve(name.value))
            // On Android this host's own answer comes back without a lock as well, and nobody else speaks on its loopback interface.
            val check = a.check(name)
            if (check is MdnsNameCheck.Doubtful) assertEquals(MdnsDoubt.NoMulticastLockOrNoNeighbour, check.doubt)
        }
    }

    /** Whether this host let the group of a family be used, which is not for a test to decide. */
    private sealed interface Multicast {
        data object Carried : Multicast

        /** The host did not carry it, and the check said so with [doubt]. Nothing is proven about our way through it. */
        class Skipped(
            val doubt: MdnsDoubt,
        ) : Multicast
    }

    /**
     * Linux has no route for IPv6 multicast on its loopback interface, and macOS refuses it (no route to host) to a program that may not use the
     * local network, which one started over ssh may not. There the check has to say that the name is of no use, and the test says that it was
     * skipped. `.github/scripts/ipv6-multicast-lane.sh` runs it where the group has to carry it, and takes no skip.
     */
    @Test
    fun theIpv6GroupCarriesTheNameOrTheCheckSaysThatItDoesNot() {
        val address = IpAddress.V6(0xFD00_0000_0000_0000uL, 1uL)
        named(IpFamily.V6, address) { a, b, name ->
            val multicast =
                when (val check = a.check(name)) {
                    MdnsNameCheck.Answered -> Multicast.Carried
                    is MdnsNameCheck.Doubtful ->
                        when (check.doubt) {
                            MdnsDoubt.NoMulticast, MdnsDoubt.AppleMulticastEntitlement -> Multicast.Skipped(check.doubt)
                            // Its own answer came back; that nobody else speaks on the loopback interface is no surprise.
                            MdnsDoubt.NoMulticastLockOrNoNeighbour -> Multicast.Carried
                        }
                    MdnsNameCheck.NotChecked -> fail("the name is advertised and the endpoint open")
                }
            when (multicast) {
                Multicast.Carried -> {
                    assertEquals(MdnsResolution.Resolved(address), b.resolve(name.value))
                    println("IPV6-MULTICAST carried")
                }
                is Multicast.Skipped -> println("IPV6-MULTICAST skipped: ${multicast.doubt}")
            }
        }
    }

    @Test
    fun aHostWithoutAnInterfaceOfTheFamilyRefusesTheGroupAndClosesWhatItOpened() =
        runBlocking {
            val none = InterfaceEnumerator { InterfaceSnapshot.Enumerated(emptyList()) }
            val loop = network(none).enter()
            val refused = assertIs<GroupOpened.Refused>(loop.openGroup(IpFamily.V4.mdnsGroup, 5353u))
            assertEquals(DatagramRefusal.Group.NoSuchInterface, refused.why)
            loop.close()
        }

    /** The network with a count of the sockets that are open on it. */
    private class Counted(
        private val under: IceNetwork,
    ) : IceNetwork {
        val open = ArrayList<DatagramLink>()
        var opened = 0
            private set

        override fun enter(): LoopNetwork = Loop(under.enter() as HostingLoop)

        private inner class Loop(
            private val inner: HostingLoop,
        ) : HostingLoop by inner {
            override fun openGroup(
                group: IpAddress,
                port: UShort,
            ): GroupOpened =
                when (val end = inner.openGroup(group, port)) {
                    is GroupOpened.Opened -> GroupOpened.Opened(end.local, Closing(end.link), end.reach)
                    is GroupOpened.Refused -> end
                }
        }

        private inner class Closing(
            private val link: DatagramLink,
        ) : DatagramLink by link {
            init {
                opened++
                open += this
            }

            override fun close(): LinkClosed = link.close().also { open -= this }
        }
    }

    /** One socket for a family, opened by the first call that needs it, and none after [MdnsEndpoint.close] has returned. */
    @Test
    fun closingAnEndpointClosesItsSockets() =
        runBlocking(Dispatchers.Default) {
            withTimeout(WATCHDOG) {
                val network = Counted(network())
                val endpoint = MdnsEndpoint(this, network, listOf(IpFamily.V4), factory, Duration.INFINITE)
                assertEquals(0, network.opened, "nobody has asked for a name")
                assertIs<MdnsAdvertisement.Advertised>(endpoint.advertise(IpAddress.V4(0x0A000001u)))
                assertIs<MdnsAdvertisement.Advertised>(endpoint.advertise(IpAddress.V4(0x0A000002u)))
                assertEquals(1, network.opened)
                assertEquals(1, network.open.size)
                endpoint.close()
                assertEquals(0, network.open.size)
                assertIs<MdnsAdvertisement.Declined>(endpoint.advertise(IpAddress.V4(0x0A000003u)))
                assertEquals(1, network.opened, "a closed endpoint opens none")
            }
        }

    /** What the system would hold, and what it was asked. */
    private class Membership : LinkGroups {
        val held = LinkedHashSet<String>()
        var refuses: (Via) -> Boolean = { false }

        override fun join(
            group: PeerKey,
            via: Via,
            source: GroupSource,
        ): GroupChange =
            when {
                refuses(via) -> GroupChange.Refused(DatagramRefusal.Group.TooMany)
                held.add(via.toString()) -> GroupChange.Done
                else -> GroupChange.Refused(DatagramRefusal.Group.AlreadyJoined)
            }

        override fun leave(
            group: PeerKey,
            via: Via,
            source: GroupSource,
        ): GroupChange {
            assertTrue(held.remove(via.toString()), "leaves only what it joined")
            return GroupChange.Done
        }
    }

    private fun via(index: Int) = Via.of(InterfaceIndex(index.toLong()))

    private fun local(
        index: Int,
        ip: IpAddress,
    ) = LocalInterface(NetworkId("$index"), TransportAddress(ip, 0u))

    @Test
    fun membershipFollowsTheInterfacesAndAReadingThatFailedChangesNothing() {
        val lan = local(4, IpAddress.V4(0xC0000201u))
        val alias = local(4, IpAddress.V4(0xC0000202u))
        val wifi = local(7, IpAddress.V4(0xC6336401u))
        val lo = local(1, IpAddress.V4(0x7F000001u))
        val sixOnly = local(9, IpAddress.V6(0xFD00_0000_0000_0000uL, 1uL))
        var now: InterfaceSnapshot = InterfaceSnapshot.Enumerated(listOf(lo, lan, alias, sixOnly))
        val system = Membership()
        val reach = JoinedInterfaces(IpFamily.V4.mdnsGroup, system, { now }) { ids -> ids.associateWith { via(it.value.toInt()) } }

        assertEquals(listOf(via(4)), reach.interfaces(), "one membership for each interface, loopback only when alone")
        now = InterfaceSnapshot.Enumerated(listOf(lo, lan, wifi))
        assertEquals(listOf(via(4), via(7)), reach.interfaces())
        now = InterfaceSnapshot.Unavailable(InterfaceEnumerationFailure.EnumerationFailed("none"))
        assertEquals(listOf(via(4), via(7)), reach.interfaces())
        now = InterfaceSnapshot.Enumerated(listOf(lo, wifi))
        assertEquals(listOf(via(7)), reach.interfaces())
        assertEquals(setOf(via(7).toString()), system.held)
        now = InterfaceSnapshot.Enumerated(listOf(lo))
        assertEquals(listOf(via(1)), reach.interfaces())
        now = InterfaceSnapshot.Enumerated(listOf(lan, wifi))
        system.refuses = { it == via(4) }
        assertEquals(listOf(via(7)), reach.interfaces(), "one interface refused leaves the others")
        assertEquals(DatagramRefusal.Group.TooMany, reach.refusal)
    }

    /** No candidate has a link-local address, so nobody is found over a tunnel that has no other, and one that is stuck holds nothing up. */
    @Test
    fun anInterfaceNoCandidateCanBeOnIsNotJoined() {
        val tunnel = local(9, IpAddress.V6(0xFE80_0000_0000_0000uL, 1uL))
        val lan = local(4, IpAddress.V6(0xFD00_0000_0000_0000uL, 1uL))
        var there = listOf(tunnel, lan)
        val reach =
            JoinedInterfaces(IpFamily.V6.mdnsGroup, Membership(), { InterfaceSnapshot.Enumerated(there) }) { ids ->
                ids.associateWith { via(it.value.toInt()) }
            }
        assertEquals(listOf(via(4)), reach.interfaces())
        assertEquals(via(4), reach.interfaceOf(lan.address.ip))
        assertTrue(reach.isThisHost(tunnel.address.ip))
        there = listOf(tunnel)
        assertEquals(emptyList(), reach.interfaces())
    }

    /** On a host with many interfaces the system takes milliseconds to answer for each, and this is asked for every question and answer. */
    @Test
    fun theSystemIsAskedOnceForEachInterfaceAndNotForEachMessage() {
        val addresses = (1..3).flatMap { nic -> (1..4).map { local(nic, IpAddress.V4(0xC0000200u + (nic * 16 + it).toUInt())) } }
        var there = addresses
        val asked = ArrayList<String>()
        val joins = ArrayList<Via>()
        val system = Membership()
        system.refuses = { false.also { _ -> joins += it } }
        val reach =
            JoinedInterfaces(IpFamily.V4.mdnsGroup, system, { InterfaceSnapshot.Enumerated(there) }) { ids ->
                asked += ids.map { it.value }
                ids.associateWith { via(it.value.toInt()) }
            }
        repeat(20) { assertEquals(3, reach.interfaces().size) }
        assertEquals(listOf("1", "2", "3"), asked)
        assertEquals(3, joins.size)
        there = addresses.filter { it.networkId.value != "2" }
        assertEquals(2, reach.interfaces().size)
        there = addresses
        assertEquals(3, reach.interfaces().size)
        assertEquals(listOf("1", "2", "3", "2"), asked, "one that comes back may have another number")
    }

    private companion object {
        val WATCHDOG = 30.seconds
    }
}

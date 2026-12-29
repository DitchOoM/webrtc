package com.ditchoom.webrtc.ice

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.IpParse
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.Resolution
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.address.IpAddress as SocketIpAddress

/** [systemIceGathering] with this platform's own interface table and resolver, through its public surface alone. */
class SystemIceGatheringTest {
    private val loopbackV4 = IpAddress.V4(0x7F000001u)

    /** Which of them may be used beside a VPN is for [HostAddressesTest]. */
    private fun everyAddress() = HostAddresses.ofTheSystem(around = AroundVpn.Allowed)

    private fun plan(
        iceServers: List<IceServer> = emptyList(),
        offer: CandidateOffer = CandidateOffer.All,
        includeLoopback: Boolean = true,
        enumerator: InterfaceEnumerator = systemInterfaceEnumerator(),
        notices: MutableList<IceGatheringNotice> = ArrayList(),
        resolver: HostResolver = HostResolver.platform(),
        addresses: Lazy<HostAddresses> = lazyOf(everyAddress()),
    ): GatherPlan =
        runBlocking {
            withTimeout(60.seconds) {
                systemIceGathering(addresses, iceServers, offer, enumerator, includeLoopback, resolver) { notices += it }
                    .plan()
                    .also { addresses.value.close() }
            }
        }

    /** What is found later. */
    private fun GatherPlan.found(): List<FoundServer> {
        val all = ArrayList<FoundServer>()
        val names = assertIs<LaterServers.LookedUp>(later)
        runBlocking { withTimeout(60.seconds) { names.find { all += it } } }
        return all
    }

    @Test
    fun namesEveryAddressOnceOnAPortOfTheSystemsChoiceAndNoLinkLocalOne() {
        val hosts = plan().hosts
        assertTrue(hosts.any { it.ip == loopbackV4 }, "$hosts")
        assertEquals(hosts.distinct(), hosts)
        assertTrue(hosts.all { it.port.toInt() == 0 }, "$hosts")
        assertTrue(hosts.none { it.ip.toString().startsWith("fe8") }, "a link-local address needs its zone: $hosts")
    }

    @Test
    fun leavesLoopbackOutUnlessAskedForIt() {
        assertTrue(plan(includeLoopback = false).hosts.none { it.ip == loopbackV4 || it.ip == IpAddress.V6(0uL, 1uL) })
    }

    @Test
    fun thePlansEndsOpenOnThisHost() {
        val network = UdpIceNetwork(addresses = lazy { everyAddress() })
        val loop = network.enter()
        for (host in plan().hosts) {
            val opened = assertIs<EndOpened.Opened>(loop.open(host, EndFragmentation.Allowed), "$host")
            assertEquals(host.ip, opened.local.ip)
            assertTrue(opened.local.port.toInt() != 0)
            opened.link.close()
        }
        loop.close()
        network.close()
    }

    @Test
    fun aServerThatCannotBeUsedIsNamedWithItsReasonAndCostsNoHost() {
        val notices = ArrayList<IceGatheringNotice>()
        val plan =
            plan(
                listOf(
                    IceServer("turns:turn.example.org", "user", "credential"),
                    IceServer("turn:turn.example.org?transport=tcp", "user", "credential"),
                    IceServer("turn:turn.example.org"),
                    IceServer("stun:nothing.here.invalid:3478"), // never resolves (RFC 6761 section 6.4)
                ),
                notices = notices,
            )
        assertEquals(3, notices.size)
        assertTrue(plan.found().isEmpty())
        assertEquals(4, notices.size)
        val tls = assertIs<IceGatheringNotice.ServerUrlRejected>(notices[0])
        assertEquals("turns:turn.example.org", tls.url)
        assertEquals(IceServerUrlRejection.TlsTransportUnsupported, tls.reason)
        assertEquals(IceServerUrlRejection.TcpTransportUnsupported, assertIs<IceGatheringNotice.ServerUrlRejected>(notices[1]).reason)
        assertEquals("turn:turn.example.org", assertIs<IceGatheringNotice.ServerCredentialMissing>(notices[2]).url)
        assertEquals("stun:nothing.here.invalid:3478", assertIs<IceGatheringNotice.ServerUnresolved>(notices[3]).url)
        assertTrue(plan.hosts.isNotEmpty() && plan.stunServers.isEmpty() && plan.turnServers.isEmpty())
    }

    @Test
    fun serversGivenByAddressAreInThePlanWithTheirCredential() {
        val plan =
            plan(listOf(IceServer("stun:192.0.2.1:3479"), IceServer("turn:192.0.2.2", "user", "credential")), CandidateOffer.RelayedOnly)
        assertEquals(listOf(TransportAddress(IpAddress.V4(0xC0000201u), 3479u)), plan.stunServers)
        val turn = plan.turnServers.single()
        assertEquals(TransportAddress(IpAddress.V4(0xC0000202u), 3478u), turn.address)
        assertEquals("user" to "credential", turn.username to turn.password)
        assertEquals(CandidateOffer.RelayedOnly, plan.offer)
    }

    @Test
    fun anInterfaceTableThatCannotBeReadIsANoticeAndAnEmptyPlan() {
        val notices = ArrayList<IceGatheringNotice>()
        val why = InterfaceEnumerationFailure.EnumerationFailed("errno 24")
        assertEquals(emptyList(), plan(enumerator = { InterfaceSnapshot.Unavailable(why) }, notices = notices).hosts)
        assertEquals(why, assertIs<IceGatheringNotice.InterfacesUnavailable>(notices.single()).reason)
    }

    @Test
    fun aServerWithBothFamiliesIsInThePlanWithOneAddressOfEach() {
        val records =
            listOf("192.0.2.1", "2001:db8::1", "192.0.2.9", "2001:db8::9").map {
                assertIs<IpParse.Parsed>(SocketIpAddress.parse(it)).address
            }
        val plan =
            plan(
                listOf(IceServer("stun:both.example.org:3479"), IceServer("turn:both.example.org", "user", "credential")),
                resolver = { Resolution.Resolved(records) },
            )
        val v4 = TransportAddress(IpAddress.V4(0xC0000201u), 3479u)
        val v6 = TransportAddress(IpAddress.V6(0x20010DB8_00000000uL, 1uL), 3479u)
        val found = plan.found()
        assertEquals(listOf(v4, v6), found.filterIsInstance<FoundServer.Stun>().map { it.address })
        assertEquals(
            listOf(TransportAddress(v4.ip, 3478u), TransportAddress(v6.ip, 3478u)),
            found.filterIsInstance<FoundServer.Turn>().map { it.server.address },
        )
    }

    /** Nobody answers for the name of the server, and this host's own addresses have no use for it. */
    @Test
    fun thisHostsAddressesDoNotWaitForTheNameOfAServer() {
        val plan = plan(listOf(IceServer("stun:silent.example.org"), IceServer("stun:192.0.2.1")), resolver = { awaitCancellation() })
        assertTrue(plan.hosts.isNotEmpty())
        assertEquals(listOf(TransportAddress(IpAddress.V4(0xC0000201u), 3478u)), plan.stunServers)
    }

    /** One name has no answer yet when the other's server is there. */
    @Test
    fun aNameNobodyAnswersForHoldsUpNoOtherServer() {
        val address = assertIs<IpParse.Parsed>(SocketIpAddress.parse("192.0.2.1")).address
        val plan =
            plan(
                listOf(IceServer("stun:silent.example.org"), IceServer("stun:quick.example.org")),
                resolver = { if (it.ascii.startsWith("quick")) Resolution.Resolved(listOf(address)) else awaitCancellation() },
            )
        val first = CompletableDeferred<FoundServer>()
        runBlocking {
            val looking = launch { assertIs<LaterServers.LookedUp>(plan.later).find { first.complete(it) } }
            assertEquals(
                TransportAddress(IpAddress.V4(0xC0000201u), 3478u),
                assertIs<FoundServer.Stun>(
                    withTimeout(10.seconds) {
                        first.await()
                    },
                ).address,
            )
            looking.cancel()
        }
    }
}

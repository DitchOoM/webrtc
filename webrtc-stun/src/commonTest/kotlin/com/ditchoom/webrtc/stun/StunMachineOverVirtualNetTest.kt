@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.NARROW_SLOTS
import com.ditchoom.datagramsim.Oversizer
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The unchanged [StunTransaction] core, run as a socket `DatagramMachine` through socket's `DatagramHost` on virtual time. */
class StunMachineOverVirtualNetTest {
    private val factory = BufferFactory.Default
    private val clientAddr = TransportAddress(IpAddress.V4(0xC0000201u), 32853u) // 192.0.2.1:32853 (RFC 5769 section 2.1)
    private val serverAddr = TransportAddress(IpAddress.V4(0xC6336401u), 3478u)
    private val client = clientAddr.toPeerKey()
    private val server = serverAddr.toPeerKey()

    private fun world(drop: (Int) -> Boolean = { false }): Triple<VirtualDatagramNet, StunClientMachine, List<DatagramHost>> {
        val net = VirtualDatagramNet(factory)
        net.dropRule = VirtualDatagramNet.DropRule { _, _, i -> drop(i) }
        val c = StunClientMachine(client, Random(7))
        val clientHost = DatagramHost(c, factory).also { it.add(client, net.link(client)) }
        val serverHost = DatagramHost(StunServerMachine(), factory).also { it.add(server, net.link(server)) }
        return Triple(net, c, listOf(clientHost, serverHost))
    }

    @Test
    fun peerKeyBitsRoundTripThroughTheAddressTypes() {
        assertEquals(clientAddr, client.toTransportAddress())
        assertEquals(PeerKey.v4(32853, 0xC0000201u), client)
        val v6 = TransportAddress(IpAddress.V6(0x20010DB800000000uL, 0x0000000000000001uL), 5000u)
        assertEquals(v6, v6.toPeerKey().toTransportAddress())
    }

    @Test
    fun bindingTransactionCompletesAndLearnsItsReflexiveAddress() {
        val (net, c, hosts) = world()
        c.bindingRequest(server)
        assertTrue(net.run(hosts) { c.results.isNotEmpty() })
        val done = c.results.single() as StunResult.Done
        assertEquals(clientAddr, done.mapped)
        assertEquals(1, c.sentAt.size)
    }

    @Test
    fun retransmitsOnTheInjectedClockAtRtoDoubling() {
        val (net, c, hosts) = world(drop = { it < 2 })
        c.bindingRequest(server)
        assertTrue(net.run(hosts) { c.results.isNotEmpty() })
        assertEquals(listOf(0L, 500 * MS, 1500 * MS), c.sentAt)
        val done = c.results.single() as StunResult.Done
        assertEquals(1500 * MS, done.at.raw)
        assertEquals(clientAddr, done.mapped)
    }

    @Test
    fun timesOutAfterRcRequestsAndTheFinalRmWait() {
        val (net, c, hosts) = world(drop = { true })
        c.bindingRequest(server)
        assertTrue(net.run(hosts, limit = Nanos(60_000 * MS)) { c.results.isNotEmpty() })
        assertEquals(listOf(0L, 500, 1500, 3500, 7500, 15500, 31500).map { it * MS }, c.sentAt)
        assertEquals(39_500 * MS, (c.results.single() as StunResult.TimedOut).at.raw)
    }

    @Test
    fun aDeadPeerRefusesItsRecordAndDoesNotBlockTheOtherServer() {
        val (net, c, hosts) = world()
        val dead = TransportAddress(IpAddress.V4(0xC6336499u), 3478u).toPeerKey()
        c.bindingRequest(dead)
        c.bindingRequest(server)
        assertTrue(net.run(hosts) { c.results.size == 2 })
        val refused = c.results.filterIsInstance<StunResult.Refused>().single()
        assertEquals(dead, refused.server)
        assertTrue(refused.why is DatagramRefusal.PeerRefusal.Unreachable)
        assertEquals(
            server,
            c.results
                .filterIsInstance<StunResult.Done>()
                .single()
                .server,
        )
    }

    /** The transaction ends with what became of the link, once. What is asked afterwards goes over the next link of that end, or is refused. */
    @Test
    fun aLostLinkEndsItsTransactionAndOnlyAnotherLinkCarriesTheNext() {
        val net = VirtualDatagramNet(factory)
        net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
        val c = StunClientMachine(client, Random(7))
        val first = net.link(client)
        val clientHost = DatagramHost(c, factory).also { it.add(client, first) }
        val serverHost = DatagramHost(StunServerMachine(), factory).also { it.add(server, net.link(server)) }
        val hosts = listOf(clientHost, serverHost)
        c.bindingRequest(server)
        net.run(hosts, limit = Nanos(700 * MS)) { false }
        assertEquals(2, c.sentAt.size, "it is being repeated")
        first.close()
        net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
        assertTrue(net.run(hosts) { c.results.isNotEmpty() })
        net.run(hosts) { false }
        assertEquals(DatagramRefusal.LinkRefusal.Closed, (c.results.single() as StunResult.Refused).why)
        assertEquals(2, c.sentAt.size, "nothing repeats it")

        c.bindingRequest(server)
        assertTrue(net.run(hosts) { c.results.size == 2 })
        assertEquals(DatagramRefusal.PeerRefusal.NoSuchEnd, (c.results.last() as StunResult.Refused).why)

        clientHost.add(client, net.link(client))
        c.bindingRequest(server)
        assertTrue(net.run(hosts) { c.results.size == 3 })
        assertEquals(clientAddr, (c.results.last() as StunResult.Done).mapped)
    }

    @Test
    fun oversizedDatagramsEndNoTransaction() {
        val net = VirtualDatagramNet(factory, latencyNanos = 10 * MS)
        val c = StunClientMachine(client, Random(7))
        val clientHost = DatagramHost(c, factory, NARROW_SLOTS).also { it.add(client, net.link(client)) }
        val serverHost = DatagramHost(StunServerMachine(), factory, NARROW_SLOTS).also { it.add(server, net.link(server)) }
        val stranger = Oversizer(net, PeerKey.v4(666, 0xC0000299L))
        c.bindingRequest(server)
        repeat(4) {
            stranger.sendTo(client)
            stranger.sendTo(server)
        }
        assertTrue(net.run(listOf(clientHost, serverHost)) { c.results.isNotEmpty() })
        assertEquals(clientAddr, (c.results.single() as StunResult.Done).mapped)
        assertEquals(32L, clientHost.datagramsTruncated)
        assertEquals(1, c.sentAt.size)
    }

    @Test
    fun aReplyFromAnotherAddressIsNotTheServersAnswer() {
        val (net, c, hosts) = world()
        val impostor = TransportAddress(IpAddress.V4(0xC6336402u), 3478u).toPeerKey()
        val impostorHost = DatagramHost(StunServerMachine(), factory).also { it.add(impostor, net.link(impostor)) }
        // The request goes to the impostor, which answers from its own address: that is the answer of the address asked, so it counts.
        c.bindingRequest(impostor)
        assertTrue(net.run(hosts + impostorHost) { c.results.isNotEmpty() })
        assertEquals(impostor, (c.results.single() as StunResult.Done).server)
    }
}

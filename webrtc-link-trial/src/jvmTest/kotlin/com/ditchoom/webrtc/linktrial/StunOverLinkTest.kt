package com.ditchoom.webrtc.linktrial

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StunOverLinkTest {
    private val factory = BufferFactory.Default
    private val clientAddr = TransportAddress(IpAddress.V4(0xC0000201u), 32853u) // 192.0.2.1:32853 (RFC 5769 §2.1)
    private val serverAddr = TransportAddress(IpAddress.V4(0xC6336401u), 3478u)
    private val client = clientAddr.toPeerKey()
    private val server = serverAddr.toPeerKey()
    private val ms = 1_000_000L

    private fun world(drop: (Int) -> Boolean = { false }): Triple<VirtualNet, StunClientMachine, StunServerMachine> {
        val net = VirtualNet()
        net.dropRule = { _, _, i -> drop(i) }
        val c = StunClientMachine(client, Random(7))
        val s = StunServerMachine(server)
        Sim(net).also { } // keep API shape visible
        return Triple(net, c, s)
    }

    private fun run(net: VirtualNet, c: StunClientMachine, s: StunServerMachine, limit: Long): Sim {
        val sim = Sim(net)
        sim.add(Pump(net.link(client, factory), c, factory))
        sim.add(Pump(net.link(server, factory), s, factory))
        sim.runUntil(limit) { c.results.isNotEmpty() }
        return sim
    }

    @Test
    fun bindingTransactionCompletesAndLearnsItsReflexiveAddress() {
        val (net, c, s) = world()
        c.bindingRequest(server)
        run(net, c, s, 1_000 * ms)
        val done = c.results.single() as StunResult.Done
        assertEquals(clientAddr, done.mapped)
        assertEquals(1, c.sentAt.size)
    }

    @Test
    fun retransmitsOnTheInjectedClockAtRtoDoubling() {
        // The network loses the first two requests: RFC 8489 §6.2.1 sends at 0, 500 ms, 1500 ms.
        val (net, c, s) = world(drop = { it < 2 })
        c.bindingRequest(server)
        run(net, c, s, 10_000 * ms)
        assertEquals(listOf(0L, 500 * ms, 1500 * ms), c.sentAt)
        val done = c.results.single() as StunResult.Done
        assertEquals(1500 * ms, done.at.raw)
        assertEquals(clientAddr, done.mapped)
    }

    @Test
    fun timesOutAfterRcRequestsAndTheFinalRmWait() {
        val (net, c, s) = world(drop = { true })
        c.bindingRequest(server)
        run(net, c, s, 60_000 * ms)
        // Rc = 7: 0, .5, 1.5, 3.5, 7.5, 15.5, 31.5 s, then Rm * RTO = 8 s of waiting: fails at 39.5 s.
        assertEquals(listOf(0L, 500, 1500, 3500, 7500, 15500, 31500).map { it * ms }, c.sentAt)
        val r = c.results.single() as StunResult.TimedOut
        assertEquals(39_500 * ms, r.at.raw)
    }

    @Test
    fun aDeadPeerRefusesItsRecordAndDoesNotBlockTheOtherServer() {
        val (net, c, s) = world()
        val dead = TransportAddress(IpAddress.V4(0xC6336499u), 3478u).toPeerKey() // nobody is bound there
        c.bindingRequest(dead)
        c.bindingRequest(server)
        run(net, c, s, 10_000 * ms)
        val kinds = c.results.map { it::class.simpleName!! }.sorted()
        assertEquals(listOf("Done", "Refused"), kinds)
        val refused = c.results.filterIsInstance<StunResult.Refused>().single()
        assertTrue(refused.why is DatagramRefusal.NoRoute)
    }
}

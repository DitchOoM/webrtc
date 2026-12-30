@file:OptIn(InternalIoApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import com.sun.management.ThreadMXBean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.ditchoom.webrtc.stun.IpAddress as StunIp

/** What a datagram costs on its way through a shared port, in bytes of the heap: nothing, whosever it is, and also one of a stranger's. */
class SharedPortAllocatesNothingTest {
    private val memory = BufferFactory.Default
    private val here = SocketAddress(IpAddress("203.0.113.1"), Port(443))
    private val end = TransportAddress(StunIp.V4(0xCB007101u), 443u)

    /** The port, played by the test: it hands over what arrives and takes what is sent. */
    private inner class Played : SharedPortChannel {
        lateinit var each: (ReceivedDatagram) -> Unit
        var sent = 0
        private val over = CompletableDeferred<Unit>()
        override val local: SocketAddress = here
        override val maxPayload: ByteCount = 1200.bytes

        override suspend fun receiveEach(each: (ReceivedDatagram) -> Unit) {
            this.each = each
            over.await()
        }

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            way: SendWay,
        ): DatagramSend {
            sent++
            return DatagramSend.Sent
        }

        override fun way(
            from: IpAddress,
            fragmentation: EndFragmentation,
        ): SendWay = SendWay.Default

        override fun detach() {
            over.complete(Unit)
        }
    }

    private class NoLoop : ParkedLoop {
        override suspend fun park(until: DatagramWake) = Unit

        override fun wake() = Unit

        override fun now(): Nanos = Nanos(0)

        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened = error("not here")

        override fun openGroup(
            group: StunIp,
            port: UShort,
        ): GroupOpened = error("not here")

        override fun close() = Unit
    }

    private val port = Played()
    private val network =
        SharedPortNetwork(
            object : IceNetwork {
                override fun enter(): LoopNetwork = NoLoop()
            },
            port,
            memory,
            Dispatchers.Unconfined,
        )

    private fun message(
        stunClass: StunClass,
        attributes: StunMessageBuilder.() -> Unit = {},
    ): ReadBuffer = StunMessageBuilder.of(stunClass, StunMethod.Binding, TransactionId(1u, 2u, 3u), memory).apply(attributes).encode()

    private fun data(): ReadBuffer =
        memory.allocate(1000.bytes).apply {
            repeat(1000) { writeByte(23) }
            resetForRead()
        }

    private val peer = SocketAddress(IpAddress("198.51.100.7"), Port(5000))
    private val peerV6 = SocketAddress(IpAddress("2001:db8::7"), Port(5000))
    private val stranger = SocketAddress(IpAddress("192.0.2.9"), Port(9))

    @Test
    fun aDatagramOnItsWayInCostsNoMemory() {
        val sessions =
            List(100) { i ->
                (network.enter() as ParkedLoop).also {
                    it.routes.begins(Ufrag("session$i"))
                    it.routes.shown(TransportAddress(StunIp.V4(0xC6336400u + i.toUInt()), 5000u), ShownBy.Check)
                }
            }
        val links = sessions.map { (it.open(end, EndFragmentation.Forbidden) as EndOpened.Opened).link }
        val mine = links[7]
        val inbox = DatagramInbox(memory, 16, 1500)
        val outbox = DatagramOutbox(mine, memory, 4, 1500)
        outbox.put(PeerKey.of(peer), PeerKey.Unknown, message(StunClass.Request) { addText(StunAttributeType.Username, "theirs:session7") })
        outbox.consume((mine.send(outbox) as SendResult.Took).count) // the answer below is to this

        class Row(
            val what: String,
            val from: SocketAddress,
            val datagram: ReadBuffer,
            val delivered: Int,
            val answered: Int = 0,
        )
        val rows =
            listOf(
                Row("data of a peer", peer, data(), delivered = 1),
                Row("a check", stranger, message(StunClass.Request) { addText(StunAttributeType.Username, "session7:x") }, delivered = 1),
                Row("an answer", peer, message(StunClass.SuccessResponse), delivered = 1),
                Row("a question", peer, message(StunClass.Request) { addFingerprint() }, delivered = 0, answered = 1),
                Row("a question over IPv6", peerV6, message(StunClass.Request), delivered = 0, answered = 1),
                Row("a stranger's data", stranger, data(), delivered = 0),
                Row(
                    "a check for nobody",
                    stranger,
                    message(StunClass.Request) { addText(StunAttributeType.Username, "nobody:x") },
                    delivered = 0,
                ),
            )
        val lender = DatagramLender()
        val handler = DatagramHandler { port.each(it) }
        val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

        /** Datagrams that came out at the session's link. */
        fun pass(row: Row): Int {
            var out = 0
            repeat(IN_ONE_PASS) { lender.lend(row.datagram, row.from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler) }
            while (true) out += (mine.receive(inbox) as? ReceiveResult.Got ?: break).count
            return out
        }
        for (row in rows) {
            repeat(5_000) { pass(row) }
            val sent = port.sent
            assertEquals(row.delivered * IN_ONE_PASS, pass(row), row.what)
            assertEquals(row.answered * IN_ONE_PASS, port.sent - sent, row.what)
            // The compiler may use this thread for a string of its own, so the least of several windows is what the datagrams cost.
            val least =
                (1..20).minOf {
                    val before = threads.currentThreadAllocatedBytes
                    repeat(100) { pass(row) }
                    threads.currentThreadAllocatedBytes - before
                }
            assertEquals(0, least, "bytes for ${100 * IN_ONE_PASS} times ${row.what}")
        }
        assertTrue(network.slotCount <= IN_ONE_PASS, "and the memory for them is used again: ${network.slotCount}")
        closeAll(links, sessions)
        inbox.free()
    }

    @Test
    fun aDatagramOnItsWayOutCostsNoMemory() {
        val loop = network.enter() as ParkedLoop
        val link = (loop.open(end, EndFragmentation.Forbidden) as EndOpened.Opened).link
        val outbox = DatagramOutbox(link, memory, 4, 1500)
        val key = PeerKey.of(peer)
        val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val payload = data()

        fun pass() {
            repeat(4) { outbox.put(key, PeerKey.Unknown, payload) }
            outbox.consume((link.send(outbox) as SendResult.Took).count)
        }
        repeat(20_000) { pass() }
        val least =
            (1..20).minOf {
                val before = threads.currentThreadAllocatedBytes
                repeat(1_000) { pass() }
                threads.currentThreadAllocatedBytes - before
            }
        assertEquals(0, least)
        closeAll(listOf(link), listOf(loop))
    }

    /** As many as a machine has ports. One that has ended makes room for another. */
    @Test
    fun oneConnectionMoreThanThereMayBeIsRefused() {
        fun opened(loop: ParkedLoop) = loop.open(end, EndFragmentation.Forbidden)
        val loops = List(65_536) { network.enter() as ParkedLoop }
        val links = loops.map { (opened(it) as EndOpened.Opened).link }
        val another = network.enter() as ParkedLoop
        assertTrue(opened(another) is EndOpened.Refused)
        links.first().close()
        loops.first().close()
        val link = (opened(another) as EndOpened.Opened).link
        closeAll(links.drop(1) + link, loops.drop(1) + another)
    }

    private fun closeAll(
        links: List<DatagramLink>,
        loops: List<ParkedLoop>,
    ) {
        links.forEach { it.close() }
        loops.forEach { it.close() }
        network.close()
        assertEquals(0, network.routeCount)
    }

    private companion object {
        const val IN_ONE_PASS = 8
    }
}

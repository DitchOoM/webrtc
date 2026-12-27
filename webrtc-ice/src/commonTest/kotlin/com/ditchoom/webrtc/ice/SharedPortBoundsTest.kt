package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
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
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.ditchoom.webrtc.stun.IpAddress as StunIp

/** What one session of a shared port may take of what they share, each bound met exactly. The loops do not run, so nothing depends on their speed. */
class SharedPortBoundsTest {
    private val memory = BufferFactory.Default
    private val end = TransportAddress(StunIp.V4(0xCB007101u), 443u)

    private class Played : SharedPortChannel {
        lateinit var each: (ReceivedDatagram) -> Unit
        private val over = CompletableDeferred<Unit>()
        override val local: SocketAddress = SocketAddress(IpAddress("203.0.113.1"), Port(443))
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
            sentTo += to
            return DatagramSend.Sent
        }

        val sentTo = ArrayList<SocketAddress>()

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
    private val sessions = ArrayList<Session>()

    private inner class Session {
        val loop = network.enter() as ParkedLoop
        val link: DatagramLink = (loop.open(end, EndFragmentation.Forbidden) as EndOpened.Opened).link

        init {
            sessions += this
        }

        /** How many datagrams wait for it, which it takes. */
        fun taken(): Int {
            val inbox = DatagramInbox(memory, 16, 1500)
            var n = 0
            while (true) n += (link.receive(inbox) as? ReceiveResult.Got ?: break).count
            inbox.free()
            return n
        }

        fun asks(id: UInt) {
            val outbox = DatagramOutbox(link, memory, 1, 1500)
            outbox.put(PeerKey.of(peer(0)), PeerKey.Unknown, stun(StunClass.Request, id))
            outbox.consume((link.send(outbox) as SendResult.Took).count)
            outbox.free()
        }
    }

    @AfterTest
    fun nothingStays() {
        for (s in sessions) {
            s.link.close()
            s.loop.close()
        }
        assertEquals(0, network.routeCount, "ways to sessions that are over")
        assertEquals(network.slotCount, network.spareSlotCount, "memory of sessions that are over")
        network.close()
    }

    private val lender = DatagramLender()
    private val handler = DatagramHandler { port.each(it) }

    private fun arrives(
        from: SocketAddress,
        datagram: ReadBuffer,
    ) = lender.lend(datagram, from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)

    private fun peer(n: Int) = SocketAddress(IpAddress.V4(0x0A000000 + n), Port(5000))

    private fun at(n: Int) = TransportAddress(StunIp.V4(0x0A000000u + n.toUInt()), 5000u)

    private fun stun(
        stunClass: StunClass,
        id: UInt,
    ): ReadBuffer = StunMessageBuilder.of(stunClass, StunMethod.Binding, TransactionId(id, 2u, 3u), memory).encode()

    private fun data(): ReadBuffer =
        memory.allocate(64.bytes).apply {
            repeat(64) { writeByte(23) }
            resetForRead()
        }

    /** An address as a socket hands it out, with what the system wants of it already made. */
    private class OfTheSocket(
        override val ip: IpAddress,
        override val port: Port,
    ) : SocketAddress

    /** One that is written down is made into the system's anew for each send: 288 bytes and 2 microseconds of a JVM. */
    @Test
    fun whoHasBeenHeardIsSentToByTheSocketsOwnAddress() {
        val session = Session()
        session.loop.routes.shown(at(0), ShownBy.Answer)
        session.asks(1u)
        val heard = OfTheSocket(peer(0).ip, peer(0).port)
        arrives(heard, data())
        assertEquals(1, session.taken())
        session.asks(2u)
        assertSame(heard, port.sentTo.last())
    }

    /** Forty that are flooded at the same time have less room each, and a peer that sends one datagram still finds a place for it. */
    @Test
    fun howeverManyAreFloodedAnotherHasRoom() {
        val flooded = List(40) { i -> Session().also { it.loop.routes.shown(at(i), ShownBy.Answer) } }
        val other = Session().also { it.loop.routes.shown(at(40), ShownBy.Answer) }
        repeat(200) { for (i in flooded.indices) arrives(peer(i), data()) }
        arrives(peer(40), data())
        assertEquals(1, other.taken())
        for (f in flooded) assertTrue(f.taken() in 32..128)
    }

    /** The one shown last stays longest, and the one that was shown before all others goes, unless it was shown again. */
    @Test
    fun aSessionHasEightAddresses() {
        val session = Session()
        for (i in 0 until 8) session.loop.routes.shown(at(i), ShownBy.Check)
        session.loop.routes.shown(at(0), ShownBy.Answer)
        session.loop.routes.shown(at(8), ShownBy.Check)
        assertEquals(8, network.routeCount)
        arrives(peer(0), data())
        arrives(peer(8), data())
        assertEquals(2, session.taken())
        arrives(peer(1), data())
        assertEquals(0, session.taken(), "the oldest went")
    }

    @Test
    fun aSessionAwaitsThirtyTwoAnswers() {
        val session = Session()
        for (id in 0u..32u) session.asks(id)
        session.asks(32u) // once more, and it is one question still
        assertEquals(32, network.routeCount)
        arrives(peer(0), stun(StunClass.SuccessResponse, 0u))
        assertEquals(0, session.taken(), "the first was forgotten")
        for (id in 1u..32u) arrives(peer(0), stun(StunClass.SuccessResponse, id))
        assertEquals(32, session.taken())
    }
}

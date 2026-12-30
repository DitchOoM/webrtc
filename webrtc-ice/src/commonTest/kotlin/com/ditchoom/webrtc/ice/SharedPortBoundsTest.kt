@file:OptIn(InternalIoApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.LeakTrackingFactory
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
import com.ditchoom.io.datagram.PeerFamily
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
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.ditchoom.webrtc.stun.IpAddress as StunIp

/** What one session of a shared port may take of what they share, each bound met exactly. The loops do not run, so nothing depends on their speed. */
class SharedPortBoundsTest {
    /** What is given back can be read no more. */
    private val memory = LeakTrackingFactory()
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
        var wakes = 0

        override suspend fun park(until: DatagramWake) = Unit

        override fun wake() {
            wakes++
        }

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
    private val loops = ArrayList<NoLoop>()
    private val network =
        SharedPortNetwork(
            object : IceNetwork {
                override fun enter(): LoopNetwork = NoLoop().also { loops += it }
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
            val inbox = DatagramInbox(BufferFactory.Default, 16, 1500)
            var n = 0
            while (true) n += (link.receive(inbox) as? ReceiveResult.Got ?: break).count
            inbox.free()
            return n
        }

        fun asks(id: UInt) {
            val outbox = DatagramOutbox(link, BufferFactory.Default, 1, 1500)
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
        assertEquals(0, memory.outstandingChunks, "memory when the port is closed and its last end")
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
    ): ReadBuffer = StunMessageBuilder.of(stunClass, StunMethod.Binding, TransactionId(id, 2u, 3u), BufferFactory.Default).encode()

    private fun data(length: Int = 64): ReadBuffer =
        BufferFactory.Default.allocate(length.bytes).apply {
            repeat(length) { writeByte(23) }
            resetForRead()
        }

    /** An address as a socket hands it out, with what the system wants of it already made. */
    @OptIn(InternalAddressApi::class)
    private class OfTheSocket(
        override val ip: IpAddress,
        override val port: Port,
    ) : SocketAddress()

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
    fun aSessionHasThirtyTwoAddresses() {
        val session = Session()
        for (i in 0 until 32) session.loop.routes.shown(at(i), ShownBy.Check)
        session.loop.routes.shown(at(0), ShownBy.Answer)
        session.loop.routes.shown(at(32), ShownBy.Check)
        assertEquals(32, network.routeCount)
        arrives(peer(0), data())
        arrives(peer(32), data())
        assertEquals(2, session.taken())
        arrives(peer(1), data())
        assertEquals(0, session.taken(), "the oldest went")
    }

    @Test
    fun theAddressInUseStaysHoweverManyAreShown() {
        val session = Session()
        session.loop.routes.shown(at(0), ShownBy.Answer)
        arrives(peer(0), data())
        assertEquals(1, session.taken())
        for (i in 1..100) session.loop.routes.shown(at(i), ShownBy.Answer)
        assertEquals(32, network.routeCount)
        arrives(peer(0), data())
        assertEquals(1, session.taken())
    }

    /** Whoever has credentials can write any source into a check, and nobody answers there. */
    @Test
    fun anAddressThatAnsweredStaysHoweverManyOnlyAsk() {
        val session = Session()
        session.loop.routes.shown(at(0), ShownBy.Answer)
        for (i in 1..100) session.loop.routes.shown(at(i), ShownBy.Check)
        assertEquals(32, network.routeCount)
        arrives(peer(0), data())
        arrives(peer(100), data())
        assertEquals(2, session.taken(), "the first, and the last that asked")
    }

    /** These were all in one bucket when that was the same for every table: a look-up went through 4,096 of them. */
    @Test
    fun addressesCannotBeChosenToShareABucket() {
        val mix = -0x61c8864680b583ebL
        var inverse = mix
        repeat(6) { inverse *= 2 - mix * inverse }
        val kind = SharedPortNetwork.addressKind(PeerFamily.V6, 5000)
        val table = RouteTable("nobody", Random(1))
        val buckets = (0L until 4096L).groupBy { hi -> table.bucketOf(hi, hi * inverse, kind) }
        assertTrue(buckets.values.maxOf { it.size } < 16, "${buckets.values.maxOf { it.size }} of 4096 in one of 16384")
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

    /** A loop with nothing to wait for would not look for a while. */
    @Test
    fun whoeverIsOnAPortThatEndsIsToldAtOnce() {
        val two = List(2) { i -> Session().also { it.loop.routes.shown(at(i), ShownBy.Check) } }
        val before = loops.map { it.wakes }
        port.detach()
        assertEquals(before.map { it + 1 }, loops.map { it.wakes })
        for (s in two) assertIs<ReceiveResult.Refused>(s.link.receive(DatagramInbox(BufferFactory.Default, 1, 1500)))
    }

    /** What waits is still there when the port and the network have ended, and its memory goes with the last end. */
    @Test
    fun whatWaitsIsReadAfterThePortHasEnded() {
        val session = Session().also { it.loop.routes.shown(at(0), ShownBy.Check) }
        val late = Session().also { it.loop.routes.shown(at(1), ShownBy.Check) }
        repeat(3) { arrives(peer(0), data()) }
        repeat(3) { arrives(peer(1), data()) }
        network.close()
        assertTrue(memory.outstandingChunks > 0, "two ends are open")
        assertEquals(3, session.taken())
        session.link.close()
        assertEquals(3, late.taken())
    }

    /** One that is closed with datagrams waiting gives their places back ([nothingStays]), and takes no other. */
    @Test
    fun anEndThatClosesGivesBackWhatWaited() {
        val session = Session().also { it.loop.routes.shown(at(0), ShownBy.Check) }
        repeat(20) { arrives(peer(0), data()) }
        // One of them is handed over, 19 are with the loop, and the port's reader brings more.
        assertIs<ReceiveResult.Got>(session.link.receive(DatagramInbox(BufferFactory.Default, 1, 1500)))
        repeat(5) { arrives(peer(0), data()) }
        session.link.close()
        assertEquals(network.slotCount, network.spareSlotCount)
        arrives(peer(0), data())
        assertEquals(network.slotCount, network.spareSlotCount)
    }

    @Test
    fun aDatagramLargerThanItsPlaceIsLostAndTheNextIsNot() {
        val session = Session().also { it.loop.routes.shown(at(0), ShownBy.Check) }
        arrives(peer(0), data(1501))
        assertEquals(0, session.taken())
        arrives(peer(0), data(1500))
        assertEquals(1, session.taken())
    }

    /** With the least length there may be, two of a thousand would be the same in 3 cases of 100. */
    @Test
    fun aNameIsLongEnoughForThousands() =
        assertEquals(
            8,
            IceCredentials
                .random(Random(1))
                .ufrag.value.length,
        )
}

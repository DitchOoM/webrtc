package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.arrived
import com.ditchoom.datagramsim.run
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramLink
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Which datagrams ICE passes to the layer above: those from the peer's addresses, on every path, and no others. */
class IceApplicationDataSourceTest {
    private val factory = BufferFactory.Default

    private fun v4(
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((10 shl 24) or d).toUInt()), port.toUShort())

    private val upperA = PeerKey.v4(9, 0xC0000201L)
    private val upperB = PeerKey.v4(9, 0xC0000202L)
    private val a1 = v4(1, 4000)
    private val b1 = v4(2, 5000)

    private inner class Side(
        val net: VirtualDatagramNet,
        role: IceRole,
        seed: Int,
        local: PeerKey,
        remote: PeerKey,
    ) {
        val upper = PayloadPeer(local, remote)
        val ice = IceMachine(IceAgent(role, Random(seed), IceConfig(bufferFactory = factory)), upper, local, remote)
        val host = DatagramHost(ice, factory)
        val got get() = upper.received.map { it.bytes.toList() }

        fun open(at: TransportAddress) {
            host.add(at.toPeerKey(), net.link(at.toPeerKey()))
            ice.addLocalCandidate(IceCandidate.host(at))
        }
    }

    private inner class World(
        latencyMillis: Long = 0,
    ) {
        val net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)
        val alice = Side(net, IceRole.Controlling, 1, upperA, upperB)
        val bob = Side(net, IceRole.Controlled, 2, upperB, upperA)

        fun run(done: () -> Boolean) = net.run(listOf(alice.host, bob.host), limit = Nanos(net.now.raw + 60_000 * MS), done = done)

        fun runFor(millis: Long) {
            val until = net.now.raw + millis * MS
            net.run(listOf(alice.host, bob.host), limit = Nanos(until)) { net.now.raw >= until }
        }

        fun exchange() {
            alice.ice.setRemoteCredentials(bob.ice.localCredentials)
            bob.ice.setRemoteCredentials(alice.ice.localCredentials)
        }

        fun connect(): World {
            alice.open(a1)
            bob.open(b1)
            exchange()
            alice.ice.addRemoteCandidate(IceCandidate.host(b1))
            bob.ice.addRemoteCandidate(IceCandidate.host(a1))
            assertTrue(run { alice.ice.path is IcePath.Nominated && bob.ice.path is IcePath.Nominated })
            return this
        }
    }

    private fun payload(vararg bytes: Byte): ReadBuffer {
        val payload = factory.allocate(bytes.size.bytes)
        for (b in bytes) payload.writeByte(b)
        payload.resetForRead()
        return payload
    }

    /** A socket of somebody else. */
    private fun VirtualDatagramLink.send(
        to: TransportAddress,
        vararg bytes: Byte,
    ) {
        val outbox = DatagramOutbox(this, factory, 1, 1500)
        outbox.put(to.toPeerKey(), local, payload(*bytes))
        send(outbox)
    }

    @Test
    fun aStrangersDatagramNeverReachesTheLayerAbove() {
        val w = World().connect()
        val stranger = w.net.link(v4(66, 6666).toPeerKey())
        stranger.send(b1, 0x16, 6, 6)
        w.runFor(60_000)
        w.alice.upper.send(byteArrayOf(0x16, 1))
        assertTrue(w.run { w.bob.got.isNotEmpty() })
        assertEquals(listOf(listOf<Byte>(0x16, 1)), w.bob.got)
    }

    /** Signalling names an address, and only a check shows who is there (RFC 8445 section 12). */
    @Test
    fun aSignaledAddressCountsOnceACheckFromItVerified() {
        val w = World().connect()
        val named = v4(66, 6666)
        w.bob.ice.addRemoteCandidate(IceCandidate.host(named))
        w.runFor(1)
        w.bob.ice.onDatagram(arrived(named.toPeerKey(), b1.toPeerKey(), payload(0x16, 6, 6)), w.net.now)
        w.runFor(60_000)
        assertEquals(emptyList(), w.bob.got)
        assertEquals(0, w.bob.ice.waiting)
    }

    /** A handshake's first datagram may be faster than the check that was sent before it. */
    @Test
    fun dataFromASignaledAddressWaitsForTheFirstCheckFromIt() {
        val w = World()
        w.alice.open(a1)
        w.bob.open(b1)
        w.exchange()
        w.alice.ice.addRemoteCandidate(IceCandidate.host(b1))
        w.bob.ice.addRemoteCandidate(IceCandidate.host(a1))
        w.bob.host.turn(w.net.now)
        w.bob.ice.onDatagram(arrived(a1.toPeerKey(), b1.toPeerKey(), payload(0x16, 9)), w.net.now)
        assertEquals(emptyList(), w.bob.got)
        assertEquals(1, w.bob.ice.waiting)
        assertTrue(w.run { w.bob.got.isNotEmpty() })
        assertEquals(listOf(listOf<Byte>(0x16, 9)), w.bob.got)
        assertEquals(0, w.net.now.raw / MS, "it waits for the check and for nothing else")
    }

    /** Strangers fill the room, and the peer's first datagram is still faster than its check. */
    @Test
    fun aPlaceThePeerHasNamedFindsRoomAmongStrangers() {
        val w = World()
        w.alice.open(a1)
        w.bob.open(b1)
        w.exchange()
        w.alice.ice.addRemoteCandidate(IceCandidate.host(b1))
        w.bob.ice.addRemoteCandidate(IceCandidate.host(a1))
        w.bob.host.turn(w.net.now)
        for (source in 1..3) {
            repeat(8) { w.bob.ice.onDatagram(arrived(v4(66, source).toPeerKey(), b1.toPeerKey(), payload(0x16, 6)), w.net.now) }
        }
        assertEquals(IceMachine.MOST_WAITING, w.bob.ice.waiting)
        w.bob.ice.onDatagram(arrived(a1.toPeerKey(), b1.toPeerKey(), payload(0x16, 9)), w.net.now)
        w.bob.ice.onDatagram(arrived(v4(66, 4).toPeerKey(), b1.toPeerKey(), payload(0x16, 6)), w.net.now)
        assertEquals(IceMachine.MOST_WAITING, w.bob.ice.waiting)
        assertTrue(w.run { w.bob.got.isNotEmpty() })
        assertEquals(listOf(listOf<Byte>(0x16, 9)), w.bob.got)
    }

    @Test
    fun aStrangersDatagramsTakeABoundedRoomAndAreForgotten() {
        val w = World().connect()
        val strangers = (0 until 20).map { w.net.link(v4(66, 6000 + it).toPeerKey()) }
        repeat(3) { n ->
            for (s in strangers) s.send(b1, 0x16, n.toByte())
            w.runFor(1)
        }
        assertTrue(w.bob.ice.waiting in 1..IceMachine.MOST_WAITING, "${w.bob.ice.waiting} waiting")
        w.runFor(20_000)
        assertEquals(0, w.bob.ice.waiting, "what no check vouched for is forgotten")
        assertTrue(w.bob.got.isEmpty())
    }

    /** Bob knows none of her addresses: she is peer-reflexive to him, and her data comes before the check that says so. */
    @Test
    fun dataThatOvertakesTheCheckThatVouchesForItsAddressWaitsForItAndArrivesInOrder() {
        val w = World().connect()
        val moved = v4(77, 7777)
        // A translator gives her another port in the middle of the session: her next datagrams come from an address nobody knows.
        w.net.rebind(a1.toPeerKey(), moved.toPeerKey())
        for (i in 1..3) w.alice.upper.send(byteArrayOf(0x16, i.toByte()))
        w.runFor(1)
        assertEquals(emptyList(), w.bob.got, "nothing vouches for ${moved.port} yet")
        assertEquals(3, w.bob.ice.waiting)
        w.alice.ice.hintNetworkChanged() // brings her consent check forward, now from the new port
        w.runFor(1)
        assertEquals(listOf(listOf<Byte>(0x16, 1), listOf<Byte>(0x16, 2), listOf<Byte>(0x16, 3)), w.bob.got)
        assertEquals(0, w.bob.ice.waiting)
    }

    @Test
    fun acrossARestartDataFromTheOldPairAndTheNewOneArrivesAndAStrangersDoesNot() {
        val w = World(latencyMillis = 20).connect()
        val a2 = v4(1, 4001)
        val b2 = v4(2, 5001)
        val stranger = w.net.link(v4(66, 6666).toPeerKey())
        w.runFor(100)
        w.alice.ice.restart(w.net.now)
        w.bob.ice.restart(w.net.now)
        w.alice.upper.send(byteArrayOf(0x16, 1))
        w.runFor(100)
        assertEquals(listOf(listOf<Byte>(0x16, 1)), w.bob.got, "the outgoing pair carries data while the new generation has none")

        w.alice.open(a2)
        w.bob.open(b2)
        w.exchange()
        w.alice.ice.addRemoteCandidate(IceCandidate.host(b2))
        w.bob.ice.addRemoteCandidate(IceCandidate.host(a2))
        // Alice writes on the old pair until bob has moved; what is in flight then reaches him after his new pair is nominated.
        var sent = 1
        var overlapping = 0
        assertTrue(
            w.run {
                val bobMoved = (w.bob.ice.path as? IcePath.Nominated)?.pair?.local?.base == b2
                val aliceMoved = (w.alice.ice.path as? IcePath.Nominated)?.pair?.local?.base == a2
                if (!aliceMoved && sent < 100) w.alice.upper.send(byteArrayOf(0x16, (++sent).toByte()))
                if (bobMoved && !aliceMoved) overlapping++
                bobMoved && aliceMoved
            },
        )
        stranger.send(b2, 0x16, 66)
        stranger.send(b1, 0x16, 66)
        w.runFor(1_000)
        assertEquals((1..sent).toList(), w.bob.got.map { it[1].toInt() }, "every datagram, once, in order, and none of the stranger's")
        assertNotEquals(b1, assertIs<IcePath.Nominated>(w.bob.ice.path).pair.local.base)
    }

    /** One datagram that left on the old pair and arrives when the new one is nominated on both sides. */
    @Test
    fun aDatagramStillInFlightOnTheOldPairWhenTheNewOneIsNominatedArrives() {
        val w = World().connect()
        w.alice.ice.restart(w.net.now)
        w.bob.ice.restart(w.net.now)
        val a2 = v4(1, 4001)
        val b2 = v4(2, 5001)
        w.alice.open(a2)
        w.bob.open(b2)
        w.exchange()
        w.alice.ice.addRemoteCandidate(IceCandidate.host(b2))
        w.bob.ice.addRemoteCandidate(IceCandidate.host(a2))
        assertTrue(w.run { (w.bob.ice.path as? IcePath.Nominated)?.pair?.local?.base == b2 })
        w.bob.ice.onDatagram(arrived(a1.toPeerKey(), b1.toPeerKey(), payload(0x16, 9)), w.net.now)
        assertEquals(listOf(listOf<Byte>(0x16, 9)), w.bob.got)
        w.alice.upper.send(byteArrayOf(0x16, 10))
        w.runFor(20_000)
        w.bob.ice.onDatagram(arrived(a1.toPeerKey(), b1.toPeerKey(), payload(0x16, 11)), w.net.now)
        assertEquals(
            listOf<Byte>(9, 10),
            w.bob.got.map { it[1] },
            "long after the data came over the new pair, the old address is nobody's",
        )
    }
}

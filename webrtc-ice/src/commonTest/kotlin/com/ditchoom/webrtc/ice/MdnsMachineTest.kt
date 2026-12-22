package com.ditchoom.webrtc.ice

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.Via
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/** By which interface a message leaves, on a host that has several. */
class MdnsMachineTest {
    private val factory = BufferFactory.Default
    private val responder = MdnsResponder(factory)
    private val machine = MdnsMachine(responder, factory)
    private val end = TransportAddress(IpAddress.V4(0u), 5353u).toPeerKey()
    private val group = TransportAddress(IpFamily.V4.mdnsGroup, 5353u).toPeerKey()
    private val lan = Via.of(InterfaceIndex(4))
    private val wifi = Via.of(InterfaceIndex(7))
    private val now = Nanos(0)

    private class Sent(
        val to: PeerKey,
        val via: Via,
        val length: Int,
    ) {
        override fun toString() = "$to $via $length"
    }

    private class On(
        private val interfaces: List<Via>,
    ) : GroupReach {
        override fun interfaces(): List<Via> = interfaces

        override fun isThisHost(address: IpAddress): Boolean = false
    }

    private class Outlet(
        var room: Int = Int.MAX_VALUE,
    ) : DatagramOutlet {
        val sent = ArrayList<Sent>()

        override fun buffer(from: PeerKey): WriteBuffer = error("a finished message is put")

        override fun cut(
            to: PeerKey,
            with: SendOptions,
        ): Put = error("a finished message is put")

        override fun put(
            to: PeerKey,
            from: PeerKey,
            payload: ReadBuffer,
            with: SendOptions,
        ): Put {
            if (room == 0) return Put.Full
            room--
            sent += Sent(to, with.via(), payload.remaining())
            payload.position(payload.limit()) // as the host leaves it
            return Put.Taken
        }

        override fun maxPayload(
            to: PeerKey,
            from: PeerKey,
        ): PayloadLimit = PayloadLimit.Unknown

        override fun pathEpoch(from: PeerKey): PathEpoch = PathEpoch.First
    }

    private fun flushed(outlet: Outlet = Outlet()): List<Sent> {
        machine.onFlush(outlet, now)
        return outlet.sent
    }

    private fun asked(
        name: MdnsHostName,
        from: TransportAddress,
        via: Via,
    ) = Arrived().apply {
        val question = MdnsMessage.encodeQuery(name.value, MdnsMessage.TYPE_A, factory)
        lend(from.toPeerKey(), end, end, group, via, Ecn.Unknown, HopLimit.Unknown, question)
    }

    private fun advertised(): MdnsHostName = MdnsHostName.random(Random(1)).also { responder.advertise(it, IpAddress.V4(0x0A000001u)) }

    @Test
    fun aQuestionLeavesOnceByEveryInterfaceAndWhole() {
        machine.joined(end, group, On(listOf(lan, wifi)))
        machine.query("x.local", end, 2.seconds, now) {}
        val sent = flushed()
        assertEquals(listOf(lan, wifi), sent.map { it.via })
        assertTrue(sent.all { it.to == group && it.length == sent[0].length && it.length > 0 }, "$sent")
        assertTrue(machine.isQuiet)
    }

    @Test
    fun whatFoundNoRoomGoesOnWhereItStoppedAndNoInterfaceHearsItTwice() {
        machine.joined(end, group, On(listOf(lan, wifi)))
        machine.query("x.local", end, 2.seconds, now) {}
        assertEquals(listOf(lan), flushed(Outlet(room = 1)).map { it.via })
        assertEquals(listOf(wifi), flushed().map { it.via })
        assertTrue(machine.isQuiet)
    }

    @Test
    fun anAnswerLeavesByTheInterfaceTheQuestionCameInOn() {
        machine.joined(end, group, On(listOf(lan, wifi)))
        val name = advertised()
        machine.onDatagram(asked(name, TransportAddress(IpAddress.V4(0x0A000002u), 5353u), wifi), now)
        assertEquals(listOf(wifi), flushed().map { it.via })
        machine.onDatagram(asked(name, TransportAddress(IpAddress.V4(0x0A000002u), 5353u), Via.Unknown), now)
        assertEquals(listOf(lan, wifi), flushed().map { it.via }, "everywhere when the link did not say")
    }

    /** RFC 6762 section 6.7: a resolver on a port of its own is answered there. Its link-local address needs the interface with it. */
    @Test
    fun anAnswerToOneHostGoesToItsAddressAsItCame() {
        machine.joined(end, group, On(listOf(lan, wifi)))
        val asker = PeerKey.v6(40_000, 0xFE80_0000_0000_0000uL.toLong(), 5L, 7)
        val question = asked(advertised(), TransportAddress(IpAddress.V4(0u), 1u), wifi)
        question.lend(asker, end, end, group, wifi, Ecn.Unknown, HopLimit.Unknown, question.payload)
        machine.onDatagram(question, now)
        assertEquals(listOf(asker), flushed().map { it.to })
    }

    @Test
    fun aQuestionWithoutATimeLimitIsStillOpenAfterAYear() {
        machine.joined(end, group, On(listOf(lan)))
        val answers = ArrayList<MdnsResolution>()
        machine.query("x.local", end, Duration.INFINITE, Nanos(5)) { answers += it }
        machine.onFlush(Outlet(), Nanos(365.days.inWholeNanoseconds))
        assertEquals(emptyList(), answers)
    }

    @Test
    fun withoutAnInterfaceNothingIsSentAndNothingIsKept() {
        machine.joined(end, group, On(emptyList()))
        machine.query("x.local", end, 2.seconds, now) {}
        assertEquals(emptyList(), flushed())
        assertTrue(machine.isQuiet)
    }
}

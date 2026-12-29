package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.MS
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.SecondStanding
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Alice has two ends that reach bob's one, and keeps the pair of the other end ready beside the one in use. Virtual time, 20 ms each way. */
class SecondPairTest : IceWorlds() {
    private val one = v4(0, 1, 4000)
    private val two = v4(1, 1, 4000)
    private val bobAt = v4(0, 2, 5000)

    private inner class Scene {
        val w = world(listOf(one, two), listOf(bobAt), 20)
        val alice = w.alice
        val bob = w.bob
        val used: TransportAddress
        val other: TransportAddress

        /** The checks alice has sent. */
        var sent = 0

        init {
            assertTrue(w.run { w.bothConnected() })
            w.runFor(10_000) // both have settled
            used = checkNotNull(alice.selected).local.base
            other = if (used == one) two else one
            alice.machine
                .mayBeSecond(w.net.now)
                .single { it.pair.local.base == other && it.standing == SecondStanding.Answers }
                .let { alice.machine.keepSecond(it.pair, w.net.now) }
            w.runFor(1_000)
            w.net.dropRule =
                VirtualDatagramNet.DropRule { from, _, _ ->
                    if (from != bobAt.toPeerKey()) sent++
                    false
                }
        }

        /** A datagram of bob's data that arrives at [end]. */
        fun dataAt(end: TransportAddress) {
            val payload = factory.allocate(20.bytes)
            repeat(20) { payload.writeByte(FIRST_OF_DTLS) }
            payload.resetForRead()
            alice.machine.onDatagram(Arrived().apply { relay(Arrived(), bobAt.toPeerKey(), end.toPeerKey(), payload) }, w.net.now)
        }
    }

    /** [millis] pass, also when nothing happens in them. */
    private fun World.goesOn(millis: Long) {
        val until = Nanos(net.now.raw + millis * MS)
        runFor(millis)
        if (net.now.raw < until.raw) net.advanceTo(until)
    }

    /** Bob sends for good where alice does not, a hundred datagrams a second. Both pairs are asked about it once a second, and not for each datagram. */
    @Test
    fun dataThatStaysOnTheOtherPairIsAQuestionASecond() {
        val s = Scene()
        repeat(1_000) {
            s.dataAt(s.other)
            s.w.goesOn(10)
        }
        // Two checks for each of ten seconds, at most three for consent, and one of the pair that is kept ready.
        assertTrue(s.sent in 10..24, "${s.sent} checks in ten seconds")
        assertEquals(
            s.used,
            s.alice.selected
                ?.local
                ?.base,
            "it answers, so it stays",
        )
    }

    /** Nobody sends any data, so only alice's nomination says that she has gone. Without it bob finds out when his own pair counts as silent, up to ten seconds later. */
    @Test
    fun thePeerIsToldOfTheMoveAtOnce() {
        val s = Scene()
        val dead = s.used.toPeerKey()
        s.w.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from == dead || to == dead }
        s.alice.machine.leaveGoneAddress(listOf(LocalInterface(NetworkId("other"), s.other)), s.w.net.now)
        assertEquals(
            s.other,
            s.alice.selected
                ?.local
                ?.base,
        )
        val at = s.w.net.now.raw / MS
        assertTrue(
            s.w.run(at + 2_000) {
                s.bob.selected
                    ?.remote
                    ?.address == s.other
            },
            "bob is on ${s.bob.selected}",
        )
    }

    /** Bob has twelve addresses and asks on all of them, as a browser does. When the pair in use falls silent alice asks the others with the interval of all checks. */
    @Test
    fun theWaysThatThePeerKeepsAreAskedOneAfterTheOther() {
        val many = (1..12).map { v4(2, it, 5000) }
        val w = world(listOf(one), many, 20)
        assertTrue(w.run { w.bothConnected() })
        w.runFor(10_000)
        val used = checkNotNull(w.alice.selected).remote.address
        for (at in many - used) {
            val now = w.net.now
            val pair =
                w.bob.machine
                    .mayBeSecond(now)
                    .single { it.pair.local.base == at }
                    .pair
            w.bob.machine.keepSecond(pair, now)
            w.goesOn(100)
        }
        val asked = LinkedHashMap<TransportAddress, Long>()
        val began = w.net.now.raw
        w.net.dropRule =
            VirtualDatagramNet.DropRule { from, to, _ ->
                val address = to.toTransportAddress()
                if (from == one.toPeerKey() && address != used) asked.getOrPut(address) { (w.net.now.raw - began) / MS }
                from == used.toPeerKey() || to == used.toPeerKey()
            }
        w.runFor(20_000)
        val times = asked.values.sorted()
        assertEquals(11, times.size, "$asked")
        assertTrue(times.zipWithNext { a, b -> b - a }.all { it >= 50 }, "$times")
        assertTrue(
            w.alice.selected
                ?.remote
                ?.address != used &&
                w.bothConnected(),
            "${w.alice.selected}",
        )
    }

    private companion object {
        const val FIRST_OF_DTLS: Byte = 0x16
    }
}

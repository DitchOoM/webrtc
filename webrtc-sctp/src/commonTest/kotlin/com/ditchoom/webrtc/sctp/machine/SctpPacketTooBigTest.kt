@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.sctp.machine

import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A route that drops under an association that already cut its DATA chunks (RFC 9260 section 6.1: a chunk keeps its TSN and
 * its size, it cannot be re-cut). The association has to learn the new limit from the outlet and from the silence, and finish
 * the transfer on the smaller size. Every bound below is the protocol's arithmetic in virtual time, not a wait for a machine.
 */
class SctpPacketTooBigTest {
    private val count = 40

    private fun world(): SctpStackWorld = SctpStackWorld()

    @Test
    fun theRouteDropsTo1000WhileFragmentsOfTheTransferAreOutstandingAndEveryMessageStillArrivesOnceInOrder() {
        if (!engineCryptoAvailable()) return
        // every datagram waits 100 ms in the link before the net takes it, so those sent just before the drop meet the new limit
        // there and are lost, as in-flight datagrams are when a route changes
        val w = SctpStackWorld(impairment = Impairment { _, _, _, _ -> Fate.After(100 * MS) })
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() })
        w.send(0, count)
        assertTrue(
            w.runUntil {
                w.server.received.size >= 3 &&
                    !w.client.link
                        .nextRelease()
                        .isIdle
            },
            w.describe(),
        )
        val droppedAt = w.net.now.raw
        w.routeDropsTo(1000)
        assertTrue(w.runUntil(limitMillis = 600_000) { w.server.received.size == count }, w.describe())
        assertEquals((0 until count).toList(), w.server.received.map { it.first })
        assertTrue(!w.client.aborted && !w.server.aborted, w.describe())
        val tookMillis = (w.net.now.raw - droppedAt) / MS
        assertTrue(tookMillis < 30_000, "finished $tookMillis ms of virtual time after the route dropped: " + w.describe())
    }

    @Test
    fun theRouteDropsTo1000BeforeTheFirstMessageAndTheTransferAdaptsFromTheFirstRefusal() {
        if (!engineCryptoAvailable()) return
        val w = world()
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() })
        w.routeDropsTo(1000)
        w.send(0, count)
        assertTrue(w.runUntil { w.server.received.size == count }, w.describe())
        assertEquals((0 until count).toList(), w.server.received.map { it.first })
        assertTrue(w.net.now.raw / MS < 30_000, w.describe())
    }

    @Test
    fun aBlackHoleThatSilentlyEatsEverythingOver1000IsFoundWithoutAnySignal() {
        if (!engineCryptoAvailable()) return
        // no refusal, no epoch change: a datagram over 1000 bytes just never arrives (a middlebox that drops the fragments)
        val w = SctpStackWorld(impairment = Impairment { _, _, _, bytes -> if (bytes > 1000) Fate.Lost else Fate.After(0) })
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() }, "the handshake itself is small: " + w.describe())
        w.send(0, count)
        assertTrue(w.runUntil { w.server.received.size == count }, w.describe())
        assertEquals((0 until count).toList(), w.server.received.map { it.first })
        assertTrue(!w.client.aborted && !w.server.aborted, w.describe())
        assertTrue(w.net.now.raw / MS < 120_000, "found the size after ${w.net.now.raw / MS} ms of virtual time")
    }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.sctp.machine

import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The whole lower stack of a data channel on socket's datagram contract and virtual clock: SCTP above DTLS above the link,
 * each an unchanged sans-io core behind a `DatagramMachine`. Nothing sleeps; loss, reorder, duplication and delay come from the
 * network below and every wait is the cores' own timers.
 */
class SctpOverDtlsOverVirtualNetTest {
    @Test
    fun associationOpensOverTheEstablishedDtlsAndOrderedMessagesArriveWhole() {
        val w = SctpStackWorld()
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() })
        w.send(0, 20)
        assertTrue(w.runUntil { w.server.received.size == 20 }, w.describe())
        assertEquals((0 until 20).toList(), w.server.received.map { it.first })
    }

    @Test
    fun lossReorderAndDuplicatesAreRepairedByTheTimersAndTheMessagesStayOrderedAndOnce() {
        val rnd = Random(7)
        val w =
            SctpStackWorld(
                impairment =
                    Impairment { _, _, _, _ ->
                        when (rnd.nextInt(10)) {
                            0, 1 -> Fate.Lost // 20% lost
                            2 -> Fate.Twice(rnd.nextLong(40) * MS, rnd.nextLong(40) * MS)
                            else -> Fate.After(rnd.nextLong(40) * MS) // up to 40 ms of extra delay: later datagrams overtake earlier ones
                        }
                    },
            )
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() }, "the handshakes finish on their retransmission timers")
        w.send(0, 30)
        assertTrue(w.runUntil { w.server.received.size == 30 })
        assertEquals((0 until 30).toList(), w.server.received.map { it.first }, "SCTP ordered delivery over a chaotic network")
        assertTrue(!w.client.aborted && !w.server.aborted)
    }

    @Test
    fun aRouteChangeUnderTheStackTellsTheAssociationAndTransferContinues() {
        val w = SctpStackWorld()
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() })
        w.send(0, 10)
        assertTrue(w.runUntil { w.server.received.size == 10 })
        w.routeDropsTo(1280)
        w.send(10, 20)
        assertTrue(w.runUntil { w.server.received.size == 20 }, w.describe())
        assertEquals((0 until 20).toList(), w.server.received.map { it.first })
        assertEquals(2, w.client.sctp.pathsSeen, "the epoch change (a 1500 to 1280 byte route) reached SCTP through DTLS as a second path")
    }
}

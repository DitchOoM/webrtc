@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalDtlsApi::class)

package com.ditchoom.webrtc.sctp.machine

import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.Oversizer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.InternalDtlsApi
import com.ditchoom.webrtc.sctp.LeakTrackingFactory
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import com.ditchoom.webrtc.sctp.datachannel.AssociationEnd
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The whole lower stack of a data channel on socket's datagram contract and virtual clock: SCTP above DTLS above the link,
 * each an unchanged sans-io core behind a `DatagramMachine`. Nothing sleeps; loss, reorder, duplication and delay come from the
 * network below and every wait is the cores' own timers.
 */
class SctpOverDtlsOverVirtualNetTest {
    @Test
    fun associationOpensOverTheEstablishedDtlsAndOrderedMessagesArriveWhole() {
        if (!engineCryptoAvailable()) return
        val w = SctpStackWorld()
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() })
        w.send(0, 20)
        assertTrue(w.runUntil { w.server.received.size == 20 }, w.describe())
        assertEquals((0 until 20).toList(), w.server.received.map { it.first })
    }

    @Test
    fun lossReorderAndDuplicatesAreRepairedByTheTimersAndTheMessagesStayOrderedAndOnce() {
        if (!engineCryptoAvailable()) return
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
        if (!engineCryptoAvailable()) return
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

    private fun SctpMachine.end(): AssociationEnd = ending(running = { fail("it has not ended") }) { { it } }()

    /** After each datagram of the client from the first of its association on, with a transfer that is begun as soon as there is one. */
    @Test
    fun aLostLinkEndsTheAssociationAndGivesItsMemoryBack() {
        if (!engineCryptoAvailable()) return
        for (more in 1..12) {
            val trackers = ArrayList<LeakTrackingFactory>()
            val w =
                SctpStackWorld(
                    sctpConfig = {
                        SctpConfig(maxPayloadBytes = 1100, bufferFactory = LeakTrackingFactory().also { trackers += it })
                    },
                )
            assertTrue(w.runUntil { w.client.dtls.state is DtlsState.Established && w.server.dtls.state is DtlsState.Established })
            val before = w.client.link.sent
            w.client.sctp.associate()
            var isSending = false
            val at = "after $more datagrams"
            assertTrue(
                w.runUntil {
                    if (w.established() && !isSending) {
                        isSending = true
                        w.send(0, 20)
                    }
                    w.client.link.sent >= before + more
                },
                at,
            )
            w.client.sctp.send(SctpSendOptions(w.stream, PayloadProtocolId.WebRtcBinary), w.message(99)) // one the association has not read
            w.client.link.close()
            w.runUntil(limitMillis = w.net.now.raw / MS + 100) { false }
            assertEquals(AssociationEnd.LinkLost, w.client.sctp.end(), at)
            assertEquals(SctpAssociationState.Closed, w.client.sctp.state, at)
            trackers.first().assertPoolDrained(at)
            assertEquals("running", w.server.sctp.ending("running") { "$it" }, at)
        }
    }

    @Test
    fun oversizedDatagramsEndNothingAndTakeNoMemory() {
        if (!engineCryptoAvailable()) return
        val trackers = ArrayList<LeakTrackingFactory>()
        val w =
            SctpStackWorld(
                sctpConfig = {
                    SctpConfig(maxPayloadBytes = 1100, bufferFactory = LeakTrackingFactory().also { trackers += it })
                },
            )
        val stranger = Oversizer(w.net, PeerKey.v4(666, 0x0A000199L))
        w.client.sctp.associate()
        repeat(4) { stranger.sendTo(w.clientKey) }
        assertTrue(w.runUntil { w.established() })
        w.runUntil(limitMillis = w.net.now.raw / MS + 1_000) { false }
        val held = trackers.first().outstandingChunks
        val taken = trackers.first().allocations
        repeat(8) { stranger.sendTo(w.clientKey) }
        w.runUntil(limitMillis = w.net.now.raw / MS + 100) { false }
        assertEquals(96L, w.client.host.datagramsTruncated)
        assertEquals(taken, trackers.first().allocations)
        assertEquals(held, trackers.first().outstandingChunks)
        w.send(0, 5)
        repeat(4) { w.client.sctp.onCut(w.serverKey, w.clientKey, w.net.now) }
        assertTrue(w.runUntil { w.server.received.size == 5 }, w.describe())
        assertEquals("running", w.client.sctp.ending("running") { "$it" })
    }
}

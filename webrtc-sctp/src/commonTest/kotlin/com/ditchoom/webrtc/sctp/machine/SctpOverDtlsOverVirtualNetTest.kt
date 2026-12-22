@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.sctp.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsMachine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociation
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpOutput
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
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
    private val factory = BufferFactory.Default
    private val clientKey = PeerKey.v4(5000, 0x0A000101L)
    private val serverKey = PeerKey.v4(5001, 0x0A000102L)
    private val stream = StreamId(0)

    private class Side(
        val sctp: SctpMachine,
        val dtls: DtlsMachine,
        val host: DatagramHost,
        val link: ImpairedLink,
    ) {
        val received = ArrayList<Pair<Int, Nanos>>()
        var aborted = false
    }

    private class World(
        val net: VirtualDatagramNet,
        val client: Side,
        val server: Side,
    ) {
        val hosts get() = listOf(client.host, server.host)
        val links get() = listOf(client.link, server.link)
        val sides get() = listOf(client, server)
    }

    private fun world(
        latencyMillis: Long = 10,
        impairment: Impairment = Impairment.Clean,
    ): World {
        lateinit var net: VirtualDatagramNet
        net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)

        fun side(
            role: DtlsRole,
            local: PeerKey,
            peer: PeerKey,
            seed: Int,
        ): Side {
            val sctp =
                SctpMachine(SctpAssociation(SctpConfig(maxPayloadBytes = 1100), Random(seed)), local, peer, PathOverheadBytes(37 + 28))
            val dtlsConfig = DtlsConfig(bufferFactory = factory, maxDatagramSize = 1200, random = Random(seed + 100))
            val dtls = DtlsMachine(DtlsEngine(dtlsConfig), role, local, peer, sctp, factory, 1200)
            val link = ImpairedLink(net, net.link(local), factory, impairment)
            val host = DatagramHost(dtls, factory).also { it.add(local, link) }
            return Side(sctp, dtls, host, link)
        }
        return World(net, side(DtlsRole.Client, clientKey, serverKey, 1), side(DtlsRole.Server, serverKey, clientKey, 2))
    }

    private fun message(id: Int): PlatformBuffer {
        val buffer = factory.allocate(3000.bytes, ByteOrder.BIG_ENDIAN)
        buffer.writeInt(id)
        for (i in 4 until 3000) buffer.writeByte((id + i).toByte())
        buffer.resetForRead()
        return buffer
    }

    /** Collects what each association delivered, credits it, and checks the content is the message the id says it is. */
    private fun World.collect() {
        for (side in sides) {
            side.sctp.drain { out ->
                when (out) {
                    is SctpOutput.MessageReceived -> {
                        val id = out.payload.readInt()
                        assertEquals(2996, out.payload.remaining())
                        for (i in 4 until 3000) assertEquals((id + i).toByte(), out.payload.readByte(), "message $id byte $i")
                        side.received += id to net.now
                        side.sctp.consumed(out.receipt)
                    }
                    is SctpOutput.Aborted -> side.aborted = true
                    else -> Unit
                }
            }
        }
    }

    private fun World.runUntil(
        limitMillis: Long = 600_000,
        done: () -> Boolean,
    ): Boolean =
        net.run(hosts, limit = Nanos(limitMillis * MS), impaired = links, beforeTurn = { collect() }) {
            collect()
            done()
        }

    private fun World.established() =
        client.sctp.state == SctpAssociationState.Established && server.sctp.state == SctpAssociationState.Established

    private fun World.send(count: Int) {
        for (i in 0 until count) client.sctp.send(SctpSendOptions(stream, PayloadProtocolId.WebRtcBinary), message(i))
    }

    @Test
    fun associationOpensOverTheEstablishedDtlsAndOrderedMessagesArriveWhole() {
        val w = world()
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() })
        w.send(20)
        assertTrue(
            w.runUntil { w.server.received.size == 20 },
            "got ${w.server.received.size} at ${w.net.now.raw / MS} ms; client ${w.client.sctp.state} aborted=${w.client.aborted}; limit=${w.client.dtls.lastRefusal}",
        )
        assertEquals((0 until 20).toList(), w.server.received.map { it.first })
    }

    @Test
    fun lossReorderAndDuplicatesAreRepairedByTheTimersAndTheMessagesStayOrderedAndOnce() {
        val rnd = Random(7)
        val w =
            world(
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
        w.send(30)
        assertTrue(w.runUntil { w.server.received.size == 30 })
        assertEquals((0 until 30).toList(), w.server.received.map { it.first }, "SCTP ordered delivery over a chaotic network")
        assertTrue(!w.client.aborted && !w.server.aborted)
    }

    @Test
    fun aRouteChangeUnderTheStackTellsTheAssociationAndTransferContinues() {
        val w = world()
        w.client.sctp.associate()
        assertTrue(w.runUntil { w.established() })
        w.send(10)
        assertTrue(w.runUntil { w.server.received.size == 10 })
        w.client.link.inner
            .changeRoute(1280)
        w.server.link.inner
            .changeRoute(1280)
        for (i in 10 until 20) w.client.sctp.send(SctpSendOptions(stream, PayloadProtocolId.WebRtcBinary), message(i))
        assertTrue(
            w.runUntil { w.server.received.size == 20 },
            "got ${w.server.received.size} at ${w.net.now.raw / MS} ms; client ${w.client.sctp.state} aborted=${w.client.aborted}; limit=${w.client.dtls.lastRefusal}",
        )
        assertEquals((0 until 20).toList(), w.server.received.map { it.first })
        assertEquals(2, w.client.sctp.pathsSeen, "the epoch change (a 1500 to 1280 byte route) reached SCTP through DTLS as a second path")
    }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.NARROW_SLOTS
import com.ditchoom.datagramsim.Oversizer
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.arrived
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** The unchanged [DtlsEngine] as a socket `DatagramMachine` with a payload machine above it, on socket's virtual network. */
class DtlsMachineOverVirtualNetTest {
    private val factory = BufferFactory.Default
    private val clientKey = PeerKey.v4(5000, 0x0A000101L)
    private val serverKey = PeerKey.v4(5001, 0x0A000102L)

    private class Side(
        val machine: DtlsMachine,
        val upper: PayloadPeer,
        val host: DatagramHost,
        val link: ImpairedLink,
    )

    private class World(
        val net: VirtualDatagramNet,
        val client: Side,
        val server: Side,
    ) {
        val hosts get() = listOf(client.host, server.host)
        val links get() = listOf(client.link, server.link)
    }

    private val opened = ArrayList<World>()

    /** The memory of a host is given back by its close only: WebAssembly's linear memory is not collected. */
    @AfterTest
    fun closeHosts() {
        for (w in opened) for (host in w.hosts) host.close(w.net.now)
        opened.clear()
    }

    private fun world(
        seed: Int = 1,
        clientMemory: BufferFactory = factory,
        latencyMillis: Long = 0,
        impairment: Impairment = Impairment.Clean,
        version13: Boolean = true,
    ): World {
        val net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)

        fun side(
            role: DtlsRole,
            local: PeerKey,
            peer: PeerKey,
            n: Int,
        ): Side {
            val memory = if (role == DtlsRole.Client) clientMemory else factory
            val config =
                DtlsConfig(bufferFactory = memory, enableDtls13 = version13, maxDatagramSize = 1200, random = Random(seed * 10 + n))
            val upper = PayloadPeer(local, peer)
            val machine = DtlsMachine(DtlsEngine(config), role, local, peer, upper, memory, 1200)
            val link = ImpairedLink(net, net.link(local), factory, impairment)
            val host = DatagramHost(machine, factory, NARROW_SLOTS).also { it.add(local, link) }
            return Side(machine, upper, host, link)
        }
        return World(net, side(DtlsRole.Client, clientKey, serverKey, 1), side(DtlsRole.Server, serverKey, clientKey, 2)).also {
            opened +=
                it
        }
    }

    private fun World.established(): Boolean =
        client.machine.state is DtlsState.Established && server.machine.state is DtlsState.Established

    private fun bytesOf(n: Int): ByteArray = ByteArray(40) { (n + it).toByte() }

    @Test
    fun theHandshakeCompletesAndDatagramsFlowBothWaysThroughTheUpperMachines() {
        if (!engineCryptoAvailable()) return
        val w = world()
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.established() })
        for (i in 0 until 10) {
            w.client.upper.send(bytesOf(i))
            w.server.upper.send(bytesOf(100 + i))
        }
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.client.upper.received.size == 10 && w.server.upper.received.size == 10 })
        assertEquals(
            (0 until 10).map { bytesOf(it).toList() },
            w.server.upper.received
                .map { it.bytes.toList() },
        )
        assertEquals(
            (0 until 10).map { bytesOf(100 + it).toList() },
            w.client.upper.received
                .map { it.bytes.toList() },
        )
    }

    /** The host may deliver before it flushes for the first time, when the peer was faster, but never before it says that the link is ready. */
    @Test
    fun aDatagramMayComeBeforeTheFirstFlush() {
        if (!engineCryptoAvailable()) return
        for (role in listOf(DtlsRole.Server, DtlsRole.Client)) {
            val (local, peer) = if (role == DtlsRole.Server) serverKey to clientKey else clientKey to serverKey
            val machine =
                DtlsMachine(
                    DtlsEngine(DtlsConfig(bufferFactory = factory, random = Random(3))),
                    role,
                    local,
                    peer,
                    PayloadPeer(local, peer),
                    factory,
                    1200,
                )
            val other = DtlsEngine(DtlsConfig(bufferFactory = factory, random = Random(4)))
            val hello = other.start(DtlsRole.Client, Nanos(0).toInstant()).records.single()
            machine.onReady(peer, local, LinkInfo.Nothing, Nanos(0))
            machine.onDatagram(arrived(peer, local, hello), Nanos(0))
            // Both have begun: the server takes the hello, and a client, to which it is no answer, drops it.
            assertTrue(machine.state is DtlsState.Handshaking, "$role was ${machine.state}")
            machine.release()

            val closedFirst =
                DtlsMachine(
                    DtlsEngine(DtlsConfig(bufferFactory = factory, random = Random(5))),
                    role,
                    local,
                    peer,
                    PayloadPeer(local, peer),
                    factory,
                    1200,
                )
            closedFirst.close(Nanos(0))
            closedFirst.onReady(peer, local, LinkInfo.Nothing, Nanos(0))
            closedFirst.onDatagram(arrived(peer, local, other.onTimeout(Nanos(2_000_000_000).toInstant()).records.single()), Nanos(0))
            assertTrue(closedFirst.state is DtlsState.Closed, "$role was ${closedFirst.state}")
            closedFirst.release()
            other.close()
        }
    }

    @Test
    fun dtls12AlsoCompletesWhenOneSideOffersOnly12() {
        if (!engineCryptoAvailable()) return
        val w = world(version13 = false)
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.established() })
        assertEquals(DtlsVersion.Dtls12, (w.client.machine.state as DtlsState.Established).negotiatedVersion)
    }

    @Test
    fun theHandshakeSurvivesLossOfTheFirstFlightsOnTheRetransmissionClock() {
        if (!engineCryptoAvailable()) return
        // The network loses the first four datagrams it takes: the flights are sent again at the timers the core asked for.
        val w = world(latencyMillis = 20, impairment = Impairment { i, _, _, _ -> if (i < 4) Fate.Lost else Fate.After(0) })
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.established() })
        assertTrue(w.net.now.raw >= 1_000 * MS, "a lost flight waits out a retransmission timer: ${w.net.now.raw}")
    }

    /** With the round trip the checks have measured, a lost flight comes again after twice that and not after a second. */
    @Test
    fun aMeasuredPathRepeatsALostFlightSooner() {
        if (!engineCryptoAvailable()) return
        for (version13 in listOf(true, false)) {
            val times =
                listOf(false, true).map { isMeasured ->
                    val w = world(latencyMillis = 60, version13 = version13)
                    w.client.link.impairment = Impairment { i, _, _, _ -> if (i == 0) Fate.Lost else Fate.After(0) }
                    if (isMeasured) for (side in listOf(w.client, w.server)) side.machine.pathMeasured(120.milliseconds)
                    assertTrue(w.net.run(w.hosts, impaired = w.links) { w.established() })
                    w.net.now.raw / MS
                }
            val flights = if (version13) 3 else 4
            assertEquals(listOf(1_000L + flights * 60, 240L + flights * 60), times, "1.3=$version13")
        }
    }

    @Test
    fun reorderedAndDuplicatedDatagramsAreDeliveredOnceEachAndNothingIsInvented() {
        if (!engineCryptoAvailable()) return
        val w = world()
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.established() })
        val rnd = Random(99)
        // From now on: each datagram is delayed 0..30 ms (so later ones overtake earlier ones) and a third are sent twice.
        val chaos =
            Impairment { _, _, _, _ ->
                if (rnd.nextInt(3) ==
                    0
                ) {
                    Fate.Twice(rnd.nextLong(30) * MS, rnd.nextLong(30) * MS)
                } else {
                    Fate.After(rnd.nextLong(30) * MS)
                }
            }
        w.links.forEach { it.impairment = chaos }
        for (i in 0 until 40) w.client.upper.send(bytesOf(i))
        // Everything in flight lands within 30 ms, so a quiet network (nothing left to deliver) is the end of the run.
        w.net.run(w.hosts, impaired = w.links, limit = Nanos(5_000 * MS)) { false }
        val got =
            w.server.upper.received
                .map { it.bytes[0].toInt() }
        assertEquals((0 until 40).toList(), got.sorted(), "each datagram once, the duplicates dropped by the replay window")
        assertNotEquals((0 until 40).toList(), got, "the delays must have reordered something")
    }

    @Test
    fun aRouteChangeBelowShowsTheUpperMachineANewEpochAndASmallerPayloadLimit() {
        if (!engineCryptoAvailable()) return
        val w = world()
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.established() })
        w.net.run(w.hosts, impaired = w.links) { false } // settle
        val before =
            w.client.upper.limits
                .last()
        w.client.link.inner
            .changeRoute(900)
        w.server.link.inner
            .changeRoute(900)
        w.client.upper.send(bytesOf(1))
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.server.upper.received.size == 1 })
        assertEquals(2, w.client.upper.epochs.size, "the epoch changed once under the link: ${w.client.upper.epochs}")
        assertEquals(1200 - 37, before)
        assertEquals(
            900 - 37,
            w.client.upper.limits
                .last(),
        )
    }

    @Test
    fun theUpperMachineHearsWhoThePeerIsBeforeAnythingElseAndOnce() {
        if (!engineCryptoAvailable()) return
        val w = world()
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.established() })
        w.client.upper.send(bytesOf(1))
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.server.upper.received.size == 1 })
        for ((side, other) in listOf(w.client to w.server, w.server to w.client)) {
            val identity =
                side.upper.ready
                    .single()[DtlsMachine.PEER_IDENTITY]
            assertEquals(other.machine.localFingerprint, assertIs<PeerIdentity.Proven>(identity).fingerprint)
        }
    }

    /** At every datagram of the handshake, and with data on its way: the end is said once, and all memory is back without a [DtlsMachine.release]. */
    @Test
    fun aLostLinkEndsTheAssociationAndGivesItsMemoryBack() {
        if (!engineCryptoAvailable()) return
        for (version13 in listOf(true, false)) {
            for (sent in 1..12) {
                val tracker = LeakTrackingFactory()
                val w = world(clientMemory = tracker, latencyMillis = 20, version13 = version13)
                var asked = 0
                val at = "1.3=$version13, after $sent datagrams"
                val got =
                    w.net.run(w.hosts, impaired = w.links, beforeTurn = { if (w.established()) w.client.upper.send(bytesOf(asked++)) }) {
                        w.client.link.sent >= sent
                    }
                assertTrue(got || w.established(), at)
                if (w.established()) w.client.upper.send(bytesOf(asked))
                val wasEstablished =
                    w.client.upper.ready
                        .isNotEmpty()
                w.client.link.close()
                w.net.run(w.hosts, impaired = w.links, limit = Nanos(w.net.now.raw + 100 * MS)) { false }
                assertEquals(DatagramRefusal.LinkRefusal.Closed, assertIs<DtlsState.LinkLost>(w.client.machine.state, at).why)
                w.client.machine.close(w.net.now)
                assertIs<DtlsState.LinkLost>(w.client.machine.state, "$at, closed afterwards")
                assertEquals(listOf<DatagramRefusal>(DatagramRefusal.LinkRefusal.Closed), w.client.upper.losses, at)
                assertEquals(if (wasEstablished) 1 else 0, w.client.upper.ready.size, at)
                tracker.assertPoolDrained(at)
                w.client.machine.release()
                tracker.assertPoolDrained("$at, released as well")
            }
        }
    }

    /** From a stranger they are nobody's news, and from the peer's address they are a loss like any other. */
    @Test
    fun oversizedDatagramsEndNothingAndTakeNoMemory() {
        if (!engineCryptoAvailable()) return
        val tracker = LeakTrackingFactory()
        val w = world(clientMemory = tracker, latencyMillis = 20)
        val stranger = Oversizer(w.net, PeerKey.v4(666, 0x0A000199L))
        val flood: (Nanos) -> Unit = {
            stranger.sendTo(clientKey)
            stranger.sendTo(serverKey)
        }
        var turns = 0
        val few: (Nanos) -> Unit = { if (turns++ < 20) flood(it) }
        assertTrue(w.net.run(w.hosts, impaired = w.links, beforeTurn = few) { w.established() }, "a handshake under them")
        w.net.run(w.hosts, impaired = w.links) { false }
        val held = tracker.outstandingChunks
        val taken = tracker.allocations
        repeat(100) {
            flood(w.net.now)
            w.net.run(w.hosts, impaired = w.links) { false }
        }
        assertTrue(w.client.host.datagramsTruncated >= 800, "${w.client.host.datagramsTruncated}")
        assertEquals(taken, tracker.allocations)
        assertEquals(held, tracker.outstandingChunks)
        assertEquals(0, w.client.upper.cuts)
        w.client.machine.onCut(serverKey, clientKey, w.net.now)
        assertEquals(1, w.client.upper.cuts)
        w.client.upper.send(bytesOf(1))
        assertTrue(w.net.run(w.hosts, impaired = w.links) { w.server.upper.received.size == 1 })
        assertTrue(w.established() && !w.client.upper.lost && !w.server.upper.lost)
    }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalDtlsApi::class, InternalSctpApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.TurnServerMachine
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
import com.ditchoom.webrtc.dtls.InternalDtlsApi
import com.ditchoom.webrtc.ice.CandidateType
import com.ditchoom.webrtc.ice.ComponentId
import com.ditchoom.webrtc.ice.Foundation
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IceOutput
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.IceTransport
import com.ditchoom.webrtc.ice.TurnMachine
import com.ditchoom.webrtc.ice.TurnState
import com.ditchoom.webrtc.sctp.InternalSctpApi
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociation
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpOutput
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import com.ditchoom.webrtc.sctp.dcep.ChannelType
import com.ditchoom.webrtc.sctp.dcep.ChannelTypeReliability
import com.ditchoom.webrtc.sctp.dcep.DataChannelDecodeResult
import com.ditchoom.webrtc.sctp.dcep.DataChannelMessage
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * ICE, DTLS, SCTP and a data channel (DCEP) as machines over one virtual network, two peers on different networks: a lossy,
 * reordering, duplicating one and a slow clean one. Mid-run the pair carrying the data dies without a word and the application
 * restarts ICE. Every message must arrive once and in order, and the layers above ICE must see the route move.
 */
open class WholeStackScenarios {
    internal val factory = BufferFactory.Default
    internal val stream = StreamId(1)

    internal fun v4(
        c: Int,
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((10 shl 24) or (c shl 8) or d).toUInt()), port.toUShort())

    internal val wifiA = v4(1, 1, 4000)
    internal val cellA = v4(2, 1, 4001)
    internal val wifiB = v4(1, 2, 5000)
    internal val cellB = v4(2, 2, 5001)
    internal val upperA = PeerKey.v4(9, 0xC0000201L)
    internal val upperB = PeerKey.v4(9, 0xC0000202L)

    internal val wifiPorts = setOf(wifiA.port.toInt(), wifiB.port.toInt())

    /** The wifi network loses, reorders and duplicates; the cell network is slow and nearly clean. */
    internal fun network(seed: Int) =
        Impairment { _, from, _, _ ->
            val r = Random(seed * 1_000_003 + from.port * 31 + (counter++))
            if (from.port in wifiPorts) {
                when {
                    r.nextInt(100) < 6 -> Fate.Lost
                    r.nextInt(100) < 4 -> Fate.Twice(10 * MS + r.nextLong(30 * MS), 20 * MS + r.nextLong(40 * MS))
                    else -> Fate.After(5 * MS + r.nextLong(40 * MS))
                }
            } else {
                if (r.nextInt(100) < 1) Fate.Lost else Fate.After(60 * MS + r.nextLong(6 * MS))
            }
        }

    /** How many datagrams the network has drawn for. Each [World] begins again, so what happens in one does not depend on those before it. */
    internal var counter = 0

    internal val aliceTurnEnd = v4(1, 1, 4100)
    internal val turnServer = v4(9, 9, 3478)
    internal val relayEnd = v4(9, 9, 50000)
    internal val relayEnd2 = v4(9, 9, 50001)

    internal inner class Side(
        val ice: IceMachine,
        val sctp: com.ditchoom.webrtc.sctp.machine.SctpMachine,
        val dtls: DtlsMachine,
        val host: DatagramHost,
        val links: List<ImpairedLink>,
        val addresses: List<TransportAddress>,
        val turn: TurnMachine? = null,
    ) {
        val received = ArrayList<Int>()
        var channelOpen = false
        var aborted = false
        var opened = 0
        val lostEnds = ArrayList<TransportAddress>()

        val selected get() = (ice.path as? IcePath.Nominated)?.pair
        val connected get() = ice.state is IceConnectionState.Connected || ice.state is IceConnectionState.Completed
    }

    internal fun message(id: Int): PlatformBuffer {
        val buffer = factory.allocate(3000.bytes, ByteOrder.BIG_ENDIAN)
        buffer.writeInt(id)
        for (i in 4 until 3000) buffer.writeByte((id + i).toByte())
        buffer.resetForRead()
        return buffer
    }

    internal fun side(
        net: VirtualDatagramNet,
        iceRole: IceRole,
        dtlsRole: DtlsRole,
        seed: Int,
        addresses: List<TransportAddress>,
        local: PeerKey,
        remote: PeerKey,
        turnEnd: TransportAddress? = null,
    ): Side {
        val sctp =
            com.ditchoom.webrtc.sctp.machine.SctpMachine(
                SctpAssociation(SctpConfig(maxPayloadBytes = 1100)),
                local,
                remote,
                PathOverheadBytes(37 + 28),
            )
        val dtls =
            DtlsMachine(
                DtlsEngine(DtlsConfig(bufferFactory = factory, maxDatagramSize = 1200, random = Random(seed + 100))),
                dtlsRole,
                local,
                remote,
                sctp,
                factory,
                1200,
            )
        val ice =
            IceMachine(IceAgent(iceRole, Random(seed + 200), IceConfig(bufferFactory = factory)), dtls, local, remote, dtls::pathMeasured)
        val turn =
            turnEnd?.let {
                TurnMachine(
                    upper = ice,
                    local = it.toPeerKey(),
                    server = turnServer.toPeerKey(),
                    username = "alice",
                    password = "secret",
                    factory = factory,
                    random = Random(seed + 300),
                )
            }
        val host = DatagramHost(turn ?: ice, factory)
        val ends = addresses + listOfNotNull(turnEnd)
        val links = ends.map { ImpairedLink(net, net.link(it.toPeerKey()), factory, network(seed)) }
        ends.forEachIndexed { i, a -> host.add(a.toPeerKey(), links[i]) }
        for (a in addresses) ice.addLocalCandidate(IceCandidate.host(a))
        return Side(ice, sctp, dtls, host, links, addresses, turn)
    }

    internal inner class World(
        val relay: Boolean = false,
        turnLifetime: Duration = 600.seconds,
        /** The number of the one datagram of the net that is lost, or -1 for none. */
        val lostAt: Int = -1,
    ) {
        /** How many datagrams the net has seen (the highest number plus one). */
        var datagrams = 0
            private set

        /** The net's rule: datagram [lostAt] is lost, and so is whatever [also] says is cut. */
        fun rule(also: (PeerKey, PeerKey) -> Boolean = { _, _ -> false }) {
            net.dropRule =
                VirtualDatagramNet.DropRule { from, to, index ->
                    if (index >= datagrams) datagrams = index + 1
                    index == lostAt || also(from, to)
                }
        }

        val net = VirtualDatagramNet(factory, latencyNanos = 2 * MS)
        val server =
            if (relay) {
                TurnServerMachine(
                    turnServer.toPeerKey(),
                    listOf(relayEnd.toPeerKey(), relayEnd2.toPeerKey()),
                    factory,
                    mapOf("alice" to "secret"),
                    lifetime = turnLifetime,
                )
            } else {
                null
            }
        val serverHost =
            server?.let {
                DatagramHost(it, factory).also { h ->
                    h.add(turnServer.toPeerKey(), net.link(turnServer.toPeerKey()))
                    h.add(relayEnd.toPeerKey(), net.link(relayEnd.toPeerKey()))
                    h.add(relayEnd2.toPeerKey(), net.link(relayEnd2.toPeerKey()))
                }
            }
        val alice =
            side(
                net,
                IceRole.Controlling,
                DtlsRole.Client,
                1,
                if (relay) listOf(wifiA) else listOf(wifiA, cellA),
                upperA,
                upperB,
                turnEnd = if (relay) aliceTurnEnd else null,
            )
        val bob = side(net, IceRole.Controlled, DtlsRole.Server, 2, if (relay) listOf(wifiB) else listOf(wifiB, cellB), upperB, upperA)
        val sides get() = listOf(alice, bob)
        val hosts get() = listOfNotNull(alice.host, bob.host, serverHost)
        val links get() = alice.links + bob.links

        init {
            counter = 0
            rule()
            if (!relay) exchange()
        }

        /** Alice's relayed candidate: the address the allocation gave her, as the signaling would carry it. */
        fun relayCandidate(): IceCandidate.Relayed {
            val allocated = alice.turn!!.state as TurnState.Allocated
            return IceCandidate.Relayed(
                address = allocated.relayed,
                component = ComponentId.Rtp,
                transport = IceTransport.Udp,
                foundation =
                    Foundation.of(
                        CandidateType.Relayed,
                        allocated.relayed.ip.toString(),
                        turnServer.ip.toString(),
                        IceTransport.Udp,
                    ),
                priority = IceCandidate.computePriority(CandidateType.Relayed, ComponentId.Rtp),
                relatedAddress = aliceTurnEnd,
            )
        }

        /** Allocates Alice's relay on the virtual clock and tells both agents about everything, as trickle would. */
        fun signalWithRelay() {
            alice.turn!!.allocate()
            assertTrue(run(60_000) { alice.turn.state is TurnState.Allocated }, "turn ${alice.turn.state}")
            exchange()
            addRelay()
        }

        fun addRelay() {
            val relayed = relayCandidate()
            alice.ice.addLocalCandidate(relayed)
            bob.ice.addRemoteCandidate(relayed)
        }

        /** Signaling: credentials and every candidate of each side, as the application would carry them. */
        fun exchange() {
            alice.ice.setRemoteCredentials(bob.ice.localCredentials)
            bob.ice.setRemoteCredentials(alice.ice.localCredentials)
            for (a in bob.addresses) alice.ice.addRemoteCandidate(IceCandidate.host(a))
            for (a in alice.addresses) bob.ice.addRemoteCandidate(IceCandidate.host(a))
        }

        fun collect() {
            for (s in sides) {
                s.ice.drain { if (it is IceOutput.LocalEndLost) s.lostEnds += it.base }
                s.sctp.drain { out ->
                    when (out) {
                        is SctpOutput.MessageReceived -> {
                            if (out.payloadProtocolId == PayloadProtocolId.WebRtcDcep) {
                                val m = (DataChannelMessage.decode(out.payload) as? DataChannelDecodeResult.Success)?.message
                                if (m is DataChannelMessage.Open) {
                                    s.opened++
                                    s.sctp.send(
                                        SctpSendOptions(out.streamId, PayloadProtocolId.WebRtcDcep),
                                        DataChannelMessage.Ack.encode(factory),
                                    )
                                } else if (m == DataChannelMessage.Ack) {
                                    s.channelOpen = true
                                }
                            } else {
                                val id = out.payload.readInt()
                                assertEquals(2996, out.payload.remaining())
                                for (i in 4 until 3000) assertEquals((id + i).toByte(), out.payload.readByte(), "message $id byte $i")
                                s.received += id
                            }
                            s.sctp.consumed(out.receipt)
                        }
                        is SctpOutput.Aborted -> s.aborted = true
                        else -> Unit
                    }
                }
            }
        }

        fun run(
            limitMillis: Long,
            done: () -> Boolean,
        ): Boolean =
            net.run(hosts, limit = Nanos(net.now.raw + limitMillis * MS), impaired = links, beforeTurn = { collect() }) {
                collect()
                done()
            }

        fun describe() =
            "at ${net.now.raw / MS} ms: ice ${alice.ice.state}/${bob.ice.state}, sctp ${alice.sctp.state}/${bob.sctp.state}, " +
                "dtls ${alice.dtls.state}, turn ${alice.turn?.state} (server saw ${server?.requestsSeen} requests, ${server?.refreshes} refreshes, ${server?.live} live), aborted ${alice.aborted}/${bob.aborted}, got ${bob.received.size}/${alice.received.size}"

        fun send(
            from: Side,
            ids: IntRange,
        ) {
            for (i in ids) from.sctp.send(SctpSendOptions(stream, PayloadProtocolId.WebRtcBinary), message(i))
        }
    }

    internal fun World.openChannel() {
        assertTrue(run(120_000) { alice.connected && bob.connected }, describe())
        alice.sctp.associate()
        assertTrue(
            run(120_000) {
                alice.sctp.state == SctpAssociationState.Established && bob.sctp.state == SctpAssociationState.Established
            },
            describe(),
        )
        alice.sctp.send(
            SctpSendOptions(stream, PayloadProtocolId.WebRtcDcep),
            DataChannelMessage.Open(ChannelType.of(true, ChannelTypeReliability.Reliable), 0u, 0u, "chat", "").encode(factory),
        )
        assertTrue(run(120_000) { alice.channelOpen }, describe())
    }

    /**
     * A target whose DTLS engine cannot sign (a browser delegates it, and Kotlin/JS on node has no blocking ECDSA) cannot run the
     * stack; the same gap fails the DTLS and SCTP machine tests there. Reported, not hidden: see the hand-back of this step.
     */
    internal fun canRunDtls(): Boolean =
        try {
            DtlsEngine(DtlsConfig(bufferFactory = factory, maxDatagramSize = 1200, random = Random(1))).close()
            true
        } catch (e: IllegalStateException) {
            false
        }

    internal fun restartAfterTheSelectedPairDies(k: Int): Int {
        val w = World(lostAt = k)
        w.openChannel()
        assertTrue(w.run(60_000) { w.alice.selected != null }, "a pair is nominated: ${w.describe()}")
        val first = w.alice.selected!!
        val movesBefore = w.alice.ice.routeMoves
        w.send(w.alice, 0 until 40)
        w.send(w.bob, 1000 until 1020)
        assertTrue(w.run(240_000) { w.bob.received.size >= 8 }, w.describe())
        assertTrue(w.bob.received.size < 40, "the cut has to land with data in flight: ${w.describe()}")

        // the pair carrying the data goes quiet, no refusal and no epoch from the network
        val deadA = first.local.base.toPeerKey()
        val deadB = first.remote.address.toPeerKey()
        w.rule { from, to -> (from == deadA && to == deadB) || (from == deadB && to == deadA) }
        w.alice.ice.restart(w.net.now)
        w.bob.ice.restart(w.net.now)
        w.run(1) { false }
        w.exchange()
        for (a in w.alice.addresses) w.alice.ice.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.bob.ice.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.alice.ice.addRemoteCandidate(IceCandidate.host(a))
        for (a in w.alice.addresses) w.bob.ice.addRemoteCandidate(IceCandidate.host(a))

        assertTrue(w.run(600_000) { w.bob.received.size == 40 && w.alice.received.size == 20 }, w.describe())
        assertEquals((0 until 40).toList(), w.bob.received, "once and in order")
        assertEquals((1000 until 1020).toList(), w.alice.received)
        assertTrue(!w.alice.aborted && !w.bob.aborted)
        assertNotEquals(first, w.alice.selected, "the data moved to another pair")
        assertTrue(w.alice.ice.routeMoves > movesBefore, "the layers above saw the route move")
        assertTrue(w.alice.sctp.pathsSeen >= 2, "SCTP started its path estimates again: ${w.alice.sctp.pathsSeen}")
        return w.datagrams
    }

    /** Direct traffic between the two hosts is dropped both ways: the network says nothing, packets just do not arrive. */
    internal fun World.cutDirect() {
        val a = wifiA.toPeerKey()
        val b = wifiB.toPeerKey()
        rule { from, to -> (from == a && to == b) || (from == b && to == a) }
    }

    internal fun directPath(k: Int): Int {
        val w = World(lostAt = k)
        w.openChannel()
        w.send(w.alice, 0 until 10)
        w.send(w.bob, 1000 until 1005)
        assertTrue(w.run(240_000) { w.bob.received.size == 10 && w.alice.received.size == 5 }, w.describe())
        assertEquals((0 until 10).toList(), w.bob.received)
        assertEquals((1000 until 1005).toList(), w.alice.received)
        assertTrue(!w.alice.aborted && !w.bob.aborted)
        return w.datagrams
    }

    internal fun relayOnlyPath(k: Int): Int {
        val w = World(relay = true, lostAt = k)
        w.cutDirect()
        w.signalWithRelay()
        w.openChannel()
        val pair = w.alice.selected!!
        assertTrue(pair.local is IceCandidate.Relayed || pair.remote is IceCandidate.Relayed, "the pair traverses the relay: $pair")
        w.send(w.alice, 0 until 10)
        w.send(w.bob, 1000 until 1005)
        assertTrue(w.run(240_000) { w.bob.received.size == 10 && w.alice.received.size == 5 }, w.describe())
        assertEquals((0 until 10).toList(), w.bob.received)
        assertTrue(!w.alice.aborted && !w.bob.aborted)
        return w.datagrams
    }

    /**
     * One datagram of the net is lost, at every position of the run: a clean run says how many datagrams it holds, and the scenario
     * then runs once per position with that one datagram placed. Every position that ends in a failure is listed, none is skipped.
     */
    internal fun lostAtPositions(
        scenario: (Int) -> Int,
        positions: (Int) -> List<Int> = { total -> (0 until total).toList() },
    ): List<String> {
        val total = scenario(-1)
        assertTrue(total > 20, "the clean run holds the datagrams to lose: $total")
        val failures = ArrayList<String>()
        for (k in positions(total)) {
            try {
                scenario(k)
            } catch (e: Throwable) {
                failures += "datagram $k of $total: ${e::class.simpleName}: ${e.message?.lineSequence()?.firstOrNull()}"
            }
        }
        return failures
    }

    internal fun switchToTheRelayWhenTheDirectPairDies(k: Int): Int {
        val w = World(relay = true, lostAt = k)
        w.signalWithRelay()
        w.openChannel()
        assertTrue(w.run(60_000) { w.alice.selected != null }, "a pair is nominated: ${w.describe()}")
        val first = w.alice.selected!!
        // With a datagram lost at the start the relayed pair may be the first one nominated; the switch below is then from the relay to a
        // fresh relay generation, and the clean run is where the direct pair must win.
        if (k < 0) assertTrue(first.local is IceCandidate.Host, "the direct pair wins while it works: $first")
        val relayedBefore = w.server!!.relayedToPeers
        val movesBefore = w.alice.ice.routeMoves
        w.send(w.alice, 0 until 40)
        w.send(w.bob, 1000 until 1020)
        assertTrue(w.run(240_000) { w.bob.received.size >= 8 }, w.describe())
        assertTrue(w.bob.received.size < 40, "the cut has to land with data in flight: ${w.describe()}")

        w.cutDirect()
        w.alice.ice.restart(w.net.now)
        w.bob.ice.restart(w.net.now)
        w.run(1) { false }
        w.exchange()
        for (a in w.alice.addresses) w.alice.ice.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.bob.ice.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.alice.ice.addRemoteCandidate(IceCandidate.host(a))
        for (a in w.alice.addresses) w.bob.ice.addRemoteCandidate(IceCandidate.host(a))
        w.addRelay()

        assertTrue(w.run(600_000) { w.bob.received.size == 40 && w.alice.received.size == 20 }, w.describe())
        assertEquals((0 until 40).toList(), w.bob.received, "once and in order")
        assertEquals((1000 until 1020).toList(), w.alice.received)
        assertTrue(!w.alice.aborted && !w.bob.aborted)
        assertTrue(w.run(60_000) { w.alice.selected != null }, "a pair is nominated again: ${w.describe()}")
        assertTrue(w.alice.selected!!.local is IceCandidate.Relayed, "the data moved to the relay: ${w.alice.selected}")
        assertTrue(w.server.relayedToPeers > relayedBefore)
        if (first.local is IceCandidate.Host) {
            assertTrue(w.alice.ice.routeMoves > movesBefore, "the layers above saw the route move")
            assertTrue(w.alice.sctp.pathsSeen >= 2, "SCTP started its path estimates again: ${w.alice.sctp.pathsSeen}")
        }
        return w.datagrams
    }
}

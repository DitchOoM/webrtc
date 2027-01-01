package com.ditchoom.webrtc

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.NatProfile
import com.ditchoom.datagramsim.NatSite
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.VirtualPort
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.SharedPortNetwork
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A server all of whose connections are on one port, on the virtual network and the test's clock. */
class SharedPortTest {
    private val at = addressOf(SERVER, 443)

    private inner class Server(
        val test: TestScope,
        val net: VirtualIceNetwork,
    ) {
        val port = VirtualPort(net, at, BufferFactory.Default)
        val network = SharedPortNetwork(net, port, BufferFactory.Default, test.backgroundScope.coroutineContext)

        init {
            test
                .untilTheEnd()
                .coroutineContext.job
                .invokeOnCompletion { network.close() }
        }

        fun session(): NativePeerConnection =
            session(test.backgroundScope, network, hostAt(SERVER, 443)).also { pc ->
                test.backgroundScope.launch {
                    pc.incomingDataChannels.receiveAsFlow().collect { c -> test.backgroundScope.launch { runCatching { c.echoAll() } } }
                }
            }

        /** What leads to its sessions: names, addresses, questions. */
        val routes: Int get() = network.routeCount
    }

    private inner class Client(
        val server: Server,
        network: IceNetwork,
        gathering: IceGatheringPolicy,
        val far: NativePeerConnection = server.session(),
    ) {
        val pc = session(server.test.backgroundScope, network, gathering)

        init {
            server.test.backgroundScope.launch { far.hearAll(pc.localIceCandidates) }
            server.test.backgroundScope.launch { pc.hearAll(far.localIceCandidates) }
        }

        suspend fun connect(): DataChannel {
            val channel = pc.createDataChannel("chat").orFail()
            negotiate()
            TwoPeers.connected(pc)
            TwoPeers.connected(far)
            return channel
        }

        lateinit var farUfrag: String
            private set
        lateinit var farPassword: String
            private set

        suspend fun negotiate() {
            pc.offerTo(far)
            val answer = far.answerTo(pc)
            farUfrag = ufragOf(answer)
            farPassword = valueOf(answer, "a=ice-pwd:")
        }
    }

    private fun Server.client(
        ip: String,
        port: Int = 5000,
    ) = Client(this, net, hostAt(ip, port))

    private suspend fun assertEchoes(
        channel: DataChannel,
        text: String,
    ) = assertEquals(text, TwoPeers.echo(channel, text))

    @Test
    fun manyPeersOnOnePortEachHearTheirOwn() =
        sessionTest {
            val server = Server(this, testNet())
            val channels = List(PEERS) { i -> server.client("10.1.0.${i + 1}").connect() }
            for ((i, channel) in channels.withIndex()) channel.send("to $i").orFail()
            for ((i, channel) in channels.withIndex()) assertEquals("to $i", channel.nextText())
            assertEquals(
                setOf(at),
                server.net.sessionEnds
                    .filter { it.ip == at.ip }
                    .toSet(),
                "the server has one socket",
            )
            assertEquals(0, server.network.overflowed)
        }

    /** Peers behind one NAT have one address and differ in the port. */
    @Test
    fun peersBehindOneNatAreToldApart() =
        sessionTest {
            val server = Server(this, testNet())
            val nat = NatSite(server.net, addressOf("203.0.113.10", 0).ip, NatProfile.Symmetric, BufferFactory.Default)
            val channels = List(3) { i -> Client(server, nat, hostAt("192.168.0.${i + 2}", 5000)).connect() }
            for ((i, channel) in channels.withIndex()) assertEchoes(channel, "behind $i")
            assertEquals(3, nat.mapped.size, "${nat.mapped}")
        }

    /** The client asks our own port where it is seen: no server of anybody else's. */
    @Test
    fun aClientLearnsItsAddressFromTheSamePort() =
        sessionTest {
            val server = Server(this, testNet())
            val nat = NatSite(server.net, addressOf("203.0.113.10", 0).ip, NatProfile.PortRestrictedCone, BufferFactory.Default)
            val client = Client(server, nat, IceGatheringPolicy { GatherPlan(listOf(addressOf("192.168.0.2", 5000)), listOf(at)) })
            val told = ArrayList<String>()
            backgroundScope.launch { client.pc.candidateLines.collect { told += it } }
            assertEchoes(client.connect(), "hello")
            val mapped = nat.mapped.single()
            assertTrue(told.any { "${mapped.ip} ${mapped.port} typ srflx" in it }, "$told")
        }

    /** A notebook with a docking station and temporary IPv6 addresses has twenty. Data flows on the first that works while it checks the others. */
    @Test
    fun aPeerThatTriesManyAddressesIsHeardAllTheWhile() =
        sessionTest {
            val server = Server(this, testNet(latency = 20.milliseconds))
            val client = Client(server, server.net, IceGatheringPolicy { GatherPlan(List(40) { addressOf("10.0.0.${it + 1}", 5000) }) })
            val channel = client.pc.createDataChannel("chat").orFail()
            client.negotiate()
            assertEchoes(channel, "first")
            repeat(100) {
                val from = currentTime
                assertEchoes(channel, "$it")
                assertTrue(currentTime - from <= 100, "$it after ${currentTime - from} ms: SCTP had to send it again")
                delay(20.milliseconds)
            }
        }

    @Test
    fun aPeerWhosePortChangesIsFollowedAfterItsNextCheck() =
        sessionTest {
            val server = Server(this, testNet())
            val client = server.client(ALICE)
            val other = server.client(BOB).connect()
            val channel = client.connect()
            assertEchoes(channel, "before")
            server.net.net.rebind(addressOf(ALICE, 5000).toPeerKey(), addressOf("10.0.0.77", 7777).toPeerKey())
            val from = currentTime
            assertEchoes(channel, "after")
            // Its next check is at most 6 s away (RFC 7675 section 4.1), and SCTP sends again after 1, 2 and 4 s.
            assertTrue(currentTime - from <= 7_100, "after ${currentTime - from} ms")
            assertEchoes(other, "untouched")
        }

    /** The phone goes from Wi-Fi to mobile: a restart brings a second generation, on the same port at the server. */
    @Test
    fun aPeerThatRestartsFromAnotherAddressIsFollowedAndTheOldGenerationIsLetGo() =
        sessionTest {
            val server = Server(this, testNet())
            var here = addressOf(ALICE, 5000)
            val client = Client(server, server.net, IceGatheringPolicy { GatherPlan(listOf(here)) })
            val channel = client.connect()
            assertEchoes(channel, "wifi")
            testScheduler.advanceTimeBy(10.seconds)
            repeat(3) { move ->
                here = addressOf("10.0.9.${move + 1}", 6000)
                client.pc.restartIce()
                client.negotiate()
                assertEchoes(channel, "moved $move")
            }
            testScheduler.advanceTimeBy(60.seconds)
            assertEchoes(channel, "much later")
            assertEquals(1, server.network.nameCount, "one generation answers")
            val path = assertIs<PeerConnectionState.Connected>(client.far.connectionState.value).path
            assertEquals(here, assertIs<SelectedPath.Known>(path).pair.remote.address)
        }

    @Test
    fun aConnectionThatIsClosedLeavesNothingInTheTable() =
        sessionTest {
            val server = Server(this, testNet())
            repeat(5) { round ->
                val client = server.client(ALICE)
                assertEchoes(client.connect(), "round $round")
                assertTrue(server.routes > 0)
                client.pc.close()
                assertIs<PeerConnectionState.Closed>(client.far.connectionState.first { it is PeerConnectionState.Closed })
                testScheduler.advanceTimeBy(5.seconds)
                assertEquals(0, server.routes, "after round $round")
            }
            assertEquals(server.network.slotCount, server.network.spareSlotCount)
        }

    /** The last one's connection is still there, because nobody said that it is gone. */
    @Test
    fun anAddressGoesToAnotherPeerWhenTheOneThatHadItIsSilent() =
        sessionTest {
            val server = Server(this, testNet())
            val gone = server.client(ALICE)
            assertEchoes(gone.connect(), "first")
            server.net.takeDown(addressOf(ALICE, 5000)) // its socket is gone, so it can say nothing
            val next = server.client(ALICE)
            assertEchoes(next.connect(), "second")
            assertIs<PeerConnectionState.Connected>(gone.far.connectionState.value, "the first one's time is not up")
        }

    /** The description a client was given names the user of its connection and, for its own peer only, the password. */
    private fun check(
        of: Client,
        password: String,
    ): ReadBuffer {
        val key =
            BufferFactory.Default.allocate(password.length.bytes).apply {
                for (c in password) writeByte(c.code.toByte())
                resetForRead()
            }
        return StunMessageBuilder
            .of(StunClass.Request, StunMethod.Binding, TransactionId.fresh(), BufferFactory.Default)
            .addText(StunAttributeType.Username, "${of.farUfrag}:mine")
            .addUInt(StunAttributeType(0x0024u), 1u)
            .addULong(StunAttributeType(0x802Au), 1uL)
            .addMessageIntegrity(key)
            .addFingerprint()
            .encode()
    }

    private fun dtls(first: Int): ReadBuffer =
        BufferFactory.Default.allocate(64.bytes).apply {
            repeat(64) { writeByte(if (it == 0) first.toByte() else 0) }
            resetForRead()
        }

    private val stranger = SocketAddress(IpAddress("198.51.100.66"), Port(4444))
    private val alices = SocketAddress(IpAddress(ALICE), Port(5000))

    /** Whatever a stranger sends, with the right name or without: nothing is kept of it, nothing goes to it, and nobody notices. */
    @Test
    fun whatStrangersForgeCostsNothing() =
        sessionTest {
            val server = Server(this, testNet())
            val client = server.client(ALICE)
            val channel = client.connect()
            assertEchoes(channel, "before")
            testScheduler.advanceTimeBy(1.seconds)
            val routes = server.routes
            val sent = server.port.sent.size
            repeat(1_000) {
                val from = SocketAddress(stranger.ip, Port(1 + it))
                server.port.arrives(from, dtls(DTLS_DATA))
                server.port.arrives(from, dtls(DTLS_HANDSHAKE))
                server.port.arrives(from, check(client, "not the password there is"))
            }
            testScheduler.runCurrent()
            assertEquals(
                0,
                server.port.sent
                    .drop(sent)
                    .count { it.to.ip == stranger.ip },
                "nobody is answered",
            )
            assertEquals(routes, server.routes, "and nothing is kept")
            assertEquals(server.network.slotCount, server.network.spareSlotCount, "of any of it")
            val from = currentTime
            assertEchoes(channel, "after")
            assertEquals(from, currentTime, "and nothing of the client's was lost")
        }

    /** Datagrams in the client's own name reach its connection, which throws them away. */
    @Test
    fun whatIsForgedInAPeersNameDoesNotEndItsConnection() =
        sessionTest {
            val server = Server(this, testNet())
            val client = server.client(ALICE)
            val channel = client.connect()
            assertEchoes(channel, "before")
            repeat(50) {
                server.port.arrives(alices, dtls(DTLS_ALERT))
                server.port.arrives(alices, dtls(DTLS_DATA))
                server.port.arrives(alices, check(client, "not the password there is"))
                testScheduler.runCurrent()
            }
            assertEchoes(channel, "after")
        }

    /**
     * Mallory has a connection of her own, and so credentials with which a check of hers is valid. Written with Alice's address as its source it
     * must not bring her Alice's datagrams: they would be thrown away, and Alice's connection would stand still.
     */
    @Test
    fun aPeerCannotTakeAnothersAddressByNamingItAsItsSource() =
        sessionTest {
            val server = Server(this, testNet())
            val channel = server.client(ALICE).connect()
            val mallory = server.client("10.0.0.66")
            mallory.connect()
            assertEchoes(channel, "before")
            server.port.arrives(alices, check(mallory, mallory.farPassword))
            testScheduler.runCurrent()
            assertTrue(
                server.port.sent
                    .last { it.first <= 1 }
                    .to == alices,
                "her check was a valid one, and it was answered",
            )
            val from = currentTime
            assertEchoes(channel, "after")
            assertEquals(from, currentTime, "nothing of Alice's went to another")
        }

    /** One that is flooded in its peer's name has its own room and not that of the others. */
    @Test
    fun aFloodForOneConnectionLeavesRoomForTheOthers() =
        sessionTest {
            val server = Server(this, testNet())
            server.client(ALICE).connect()
            val other = server.client(BOB).connect()
            repeat(5_000) { server.port.arrives(alices, dtls(DTLS_DATA)) }
            assertTrue(server.network.slotCount <= 200, "${server.network.slotCount}")
            assertTrue(server.network.overflowed >= 4_800)
            assertEchoes(other, "still here")
        }

    /**
     * A relay may be in a network of its own, where an address is somebody else's than here (every other machine has a 172.17.0.2). Who has shown to be at
     * one there has shown nothing at the port.
     */
    @Test
    fun aPeerBehindARelayIsNotAtThePort() =
        sessionTest {
            val server = Server(this, testNet())
            val turn = addressOf("10.0.0.91", 3478)
            val relay = addressOf("10.0.0.91", 50_000)
            val relaying = TurnServerMachine(turn.toPeerKey(), listOf(relay.toPeerKey()), BufferFactory.Default, mapOf("alice" to "secret"))
            server.net.serve(backgroundScope, relaying, BufferFactory.Default, turn, relay)
            val relayed =
                IceGatheringPolicy {
                    GatherPlan(listOf(at), turnServers = listOf(TurnServer(turn, "alice", "secret")), offer = CandidateOffer.RelayedOnly)
                }
            val far = session(backgroundScope, server.network, relayed)
            val near = Client(server, server.net, hostAt(ALICE, 5000), far)
            near.pc.createDataChannel("chat").orFail()
            near.negotiate()
            TwoPeers.connected(near.pc)
            TwoPeers.connected(far)
            val strangers = server.network.strangers
            server.port.arrives(alices, dtls(DTLS_DATA))
            assertEquals(strangers + 1, server.network.strangers)
        }

    @Test
    fun whenTheApplicationClosesThePortTheConnectionsAreLost() =
        sessionTest {
            val server = Server(this, testNet())
            val client = server.client(ALICE)
            client.connect()
            server.port.detach()
            withTimeout(5.seconds) { client.far.connectionState.first { it is PeerConnectionState.Lost } }
        }

    private companion object {
        const val SERVER = "203.0.113.1"
        const val PEERS = 12
        const val DTLS_ALERT = 21
        const val DTLS_HANDSHAKE = 22
        const val DTLS_DATA = 23
    }
}

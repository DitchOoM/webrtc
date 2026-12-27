package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.NatProfile
import com.ditchoom.datagramsim.NatSite
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.VirtualPort
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.SharedPortNetwork
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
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
            test.untilTheEnd().coroutineContext.job.invokeOnCompletion { network.close() }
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
            val channel = pc.createDataChannel("chat")
            negotiate()
            TwoPeers.connected(pc)
            TwoPeers.connected(far)
            return channel
        }

        suspend fun negotiate() {
            pc.offerTo(far)
            far.answerTo(pc)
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
            for ((i, channel) in channels.withIndex()) channel.send("to $i")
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
            // Its socket gets a new name, and a stranger the old one.
            server.net.net.rebind(addressOf(ALICE, 5000).toPeerKey(), addressOf("10.0.0.77", 7777).toPeerKey())
            server.net.takeDown(addressOf(ALICE, 5000))
            val next = server.client(ALICE)
            assertEchoes(next.connect(), "second")
            assertIs<PeerConnectionState.Connected>(gone.far.connectionState.value, "the first one's time is not up")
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
    }
}

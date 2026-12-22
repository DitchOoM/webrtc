@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.AddressedDatagramChannel
import com.ditchoom.buffer.flow.DatagramReadResult
import com.ditchoom.buffer.flow.DatagramSendOptions
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.ice.vnet.NatProfile
import com.ditchoom.webrtc.ice.vnet.Vnets
import com.ditchoom.webrtc.ice.vnet.vnetAddress
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConnection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SctpDataChannelStack
import com.ditchoom.webrtc.sctp.datachannel.SctpDatagramTransport
import com.ditchoom.webrtc.sctp.datachannel.SctpRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Application data is taken from every address ICE knows as the peer's, on whatever path it arrives, and from no other. */
class IceAppDataSourceTest {
    /** Relayed data carries the peer's address, not the TURN server's, so it is accepted; and only the peer's is. */
    @Test
    fun a_relayed_pair_carries_application_data_both_ways_and_only_from_the_peer() =
        runTest {
            val meetup = Vnets.meetup(backgroundScope, profileA = NatProfile.Symmetric, profileB = NatProfile.Symmetric)
            val binder = DatagramBinder { meetup.vnet.bind(it) }
            val alice = driver(IceRole.Controlling, 1, binder)
            val bob = driver(IceRole.Controlled, 2, binder)
            assertIs<RelayGatheringResult.Gathered>(alice.relay(meetup.turnAddress, "10.0.0.2"))
            val bobRelay = assertIs<RelayGatheringResult.Gathered>(bob.relay(meetup.turnAddress, "10.0.1.2")).candidate
            alice.connectTo(bob)
            bob.connectTo(alice)
            for (side in listOf(alice, bob)) {
                side.awaitConnected()
                val pair = assertIs<IcePath.Nominated>(side.path.value).pair
                assertEquals(CandidateType.Relayed, pair.local.type)
                assertEquals(CandidateType.Relayed, pair.remote.type)
            }

            // A third client of the same TURN server: TURN permissions are per IP address, so its data does reach Bob's relay.
            val stranger =
                TurnAllocation(
                    underlying = meetup.vnet.bind(vnetAddress("203.0.113.77", 7000)),
                    server = meetup.turnAddress,
                    username = Vnets.TURN_USERNAME,
                    password = Vnets.TURN_PASSWORD,
                    random = Random(77),
                    scope = backgroundScope,
                )
            assertIs<TurnAllocationResult.Allocated>(stranger.allocate())
            stranger.send(text("stranger"), to = bobRelay.address.toSocketAddress())
            testScheduler.advanceTimeBy(1.seconds)

            for (round in 1..3) {
                alice.appDataTransport().send(text("a$round"))
                assertEquals("a$round", bob.nextAppData())
                bob.appDataTransport().send(text("b$round"))
                assertEquals("b$round", alice.nextAppData())
            }
        }

    /**
     * A NAT gives the peer a new port in the middle of a session and keeps the old one open for return traffic. What the peer
     * sends from the new port is dropped until its next consent check authenticates that port, and SCTP sends it again.
     *
     * Consent checks are at most 1.2 x 5 s apart (RFC 7675 section 4.1). SCTP retries after 1, 2, 4 s, so the first retry after
     * a check comes at most 7 s after the change. Every message arrives, in order.
     */
    @Test
    fun a_new_port_of_the_peer_is_accepted_with_its_next_check_and_the_data_channel_loses_nothing() =
        runTest {
            var worst = 0L
            for (offset in 0L..6000L step 500L) {
                val vnet = Vnets.flat()
                val port = RebindingPort(backgroundScope)
                val alice = driver(IceRole.Controlling, 10 + offset, { port.over(vnet.bind(it), vnet.bind(vnetAddress("10.0.0.1", 4999))) })
                val bob = driver(IceRole.Controlled, 9000 + offset, { vnet.bind(it) })
                alice.gatherHost("10.0.0.1", 4000)
                bob.gatherHost("10.0.0.2", 5000)
                alice.connectTo(bob)
                bob.connectTo(alice)
                alice.awaitConnected()
                bob.awaitConnected()
                val client = stack(alice, SctpRole.Client).also { it.start() }
                val server = stack(bob, SctpRole.Server).also { it.start() }
                val channel = client.open(DataChannelConfig(label = "rebind"))
                val incoming = assertIs<DataChannelConnection>(withTimeoutOrNull(TIMEOUT) { server.acceptBidirectional() })
                // A first exchange, so SCTP has measured the round trip and its timer is at its minimum.
                channel.send(DataChannelPayload.Binary(text("before")))
                assertEquals("before", incoming.receive().first().string())
                testScheduler.advanceTimeBy(offset.milliseconds)

                port.moved = true
                val at = testScheduler.currentTime
                val sent = List(5) { "after-$it" }
                sent.forEach { channel.send(DataChannelPayload.Binary(text(it))) }
                val got =
                    assertNotNull(
                        withTimeoutOrNull(TIMEOUT) {
                            incoming
                                .receive()
                                .take(sent.size)
                                .toList()
                                .map { it.string() }
                        },
                    )
                assertEquals(sent, got)
                worst = maxOf(worst, testScheduler.currentTime - at)
                incoming.send(DataChannelPayload.Binary(text("answer")))
                assertEquals("answer", withTimeoutOrNull(TIMEOUT) { channel.receive().first().string() })
            }
            println("[rebind] longest gap $worst ms")
            assertTrue(worst in 1..7_100, "the longest gap was $worst ms")
        }

    /** One local socket whose outgoing traffic appears under a second address once the NAT has [moved] it. */
    private class RebindingPort(
        private val scope: CoroutineScope,
    ) {
        var moved = false

        fun over(
            old: AddressedDatagramChannel,
            new: AddressedDatagramChannel,
        ): AddressedDatagramChannel {
            val inbound = Channel<DatagramReadResult>(Channel.UNLIMITED)
            for (socket in listOf(old, new)) {
                scope.launch {
                    while (true) inbound.send(socket.receive().also { if (it is DatagramReadResult.Closed) return@launch })
                }
            }
            return object : AddressedDatagramChannel by old {
                override suspend fun receive(): DatagramReadResult = inbound.receive()

                override suspend fun send(
                    payload: ReadBuffer,
                    to: SocketAddress,
                    options: DatagramSendOptions,
                ) = (if (moved) new else old).send(payload, to, options)
            }
        }
    }

    private fun TestScope.driver(
        role: IceRole,
        seed: Long,
        binder: DatagramBinder,
    ): IceAgentDriver = IceAgentDriver(role, Random(seed), binder, backgroundScope, clock()).also { it.start() }

    private fun TestScope.clock(): () -> Instant = { Instant.fromEpochSeconds(0) + testScheduler.currentTime.milliseconds }

    private fun TestScope.stack(
        driver: IceAgentDriver,
        role: SctpRole,
    ): SctpDataChannelStack {
        val data = driver.appDataTransport()
        val transport =
            object : SctpDatagramTransport {
                override suspend fun send(packet: ReadBuffer) = data.send(packet)

                override suspend fun receive(): ReadBuffer? = (data.receive() as? IceDataReadResult.Received)?.packet

                override fun close() = data.close()
            }
        return SctpDataChannelStack(transport, backgroundScope, clock(), role, random = Random(5))
    }

    private suspend fun IceAgentDriver.relay(
        server: SocketAddress,
        ip: String,
    ) = gatherRelay(server, Vnets.TURN_USERNAME, Vnets.TURN_PASSWORD, ip, 6000)

    private fun IceAgentDriver.connectTo(peer: IceAgentDriver) {
        setRemoteCredentials(peer.localCredentials)
        peer.localCandidates.forEach { addRemoteCandidate(it) }
    }

    private suspend fun IceAgentDriver.awaitConnected() =
        assertNotNull(
            withTimeoutOrNull(TIMEOUT) { state.first { it is IceConnectionState.Connected || it is IceConnectionState.Completed } },
            "ICE connected",
        )

    private suspend fun IceAgentDriver.nextAppData(): String =
        assertIs<IceDataReadResult.Received>(withTimeoutOrNull(TIMEOUT) { appDataTransport().receive() }).packet.string()

    private fun DataChannelPayload.string(): String = assertIs<DataChannelPayload.Binary>(this).bytes.string()

    private fun ReadBuffer.string(): String = CharArray(remaining()) { get(position() + it).toInt().toChar() }.concatToString()

    private fun text(s: String): ReadBuffer {
        val b = BufferFactory.managed().allocate(s.length, ByteOrder.BIG_ENDIAN)
        s.forEach { b.writeByte(it.code.toByte()) }
        b.resetForRead()
        return b
    }

    private companion object {
        val TIMEOUT = 60.seconds
    }
}

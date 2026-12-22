@file:OptIn(ExperimentalTime::class, ExperimentalDatagramApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.ice.vnet.Vnets
import com.ditchoom.webrtc.ice.vnet.vnetAddress
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConnection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SctpDataChannelStack
import com.ditchoom.webrtc.sctp.datachannel.SctpDatagramTransport
import com.ditchoom.webrtc.sctp.datachannel.SctpRole
import com.ditchoom.webrtc.sctp.datachannel.send
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * Proves the **production** [IceAgentDriver] (webrtc-ice `commonMain`) — the promoted W5 composition —
 * establishes ICE over a [DatagramBinder] and carries a real [SctpDataChannelStack] over its
 * [IceAgentDriver.appDataTransport], entirely under `runTest` virtual time. This is the transport
 * `PeerConnection` (W6) composes; the existing `IceDriver`/`IceSctpEndToEndTest` prove the same wiring
 * with the test harness, and this proves the code that actually ships.
 */
class IceAgentDriverTest {
    private val timeout = 60.seconds
    private val epoch = Instant.fromEpochSeconds(0)

    // Adapt the ice-layer app-data seam to the sctp-layer transport interface (identical shapes; the
    // webrtc root owns this adapter in production — here it is inline so the ice module stays sctp-free).
    private fun com.ditchoom.webrtc.ice.IceDataTransport.asSctpTransport(): SctpDatagramTransport =
        object : SctpDatagramTransport {
            override suspend fun send(packet: ReadBuffer) = this@asSctpTransport.send(packet)

            override suspend fun receive(): ReadBuffer? =
                when (val read = this@asSctpTransport.receive()) {
                    is IceDataReadResult.Received -> read.packet
                    IceDataReadResult.Closed -> null
                }

            override fun close() = this@asSctpTransport.close()
        }

    @Test
    fun ice_agent_driver_carries_a_data_channel_end_to_end() =
        runTest {
            val vnet = Vnets.flat()
            val binder = DatagramBinder { vnet.bind(it) }
            val clock: () -> Instant = { epoch + testScheduler.currentTime.milliseconds }
            val alice = driver(IceRole.Controlling, seed = 101, binder, backgroundScope, clock)
            val bob = driver(IceRole.Controlled, seed = 102, binder, backgroundScope, clock)
            alice.start()
            bob.start()
            alice.gatherHost("10.0.0.1", 4000)
            bob.gatherHost("10.0.0.2", 5000)
            connect(alice, bob)
            connect(bob, alice)
            assertNotNull(withTimeoutOrNull(timeout) { alice.awaitConnected() }, "alice ICE connected")
            assertNotNull(withTimeoutOrNull(timeout) { bob.awaitConnected() }, "bob ICE connected")

            val client =
                SctpDataChannelStack(
                    alice.appDataTransport().asSctpTransport(),
                    backgroundScope,
                    clock,
                    SctpRole.Client,
                    random = Random(201),
                )
            val server =
                SctpDataChannelStack(
                    bob.appDataTransport().asSctpTransport(),
                    backgroundScope,
                    clock,
                    SctpRole.Server,
                    random = Random(202),
                )
            client.start()
            server.start()

            val channel = client.open(DataChannelConfig(label = "prod-transport"))
            val incoming = withTimeoutOrNull(timeout) { server.acceptBidirectional() } as DataChannelConnection?
            assertEquals("prod-transport", assertNotNull(incoming).config.label)

            channel.send(textBuffer("hello"))
            channel.send(textBuffer("world"))
            val received =
                withTimeoutOrNull(timeout) {
                    incoming
                        .receive()
                        .take(2)
                        .toList()
                        .map { it.text() }
                }
            assertEquals(listOf("hello", "world"), received)

            incoming.send(textBuffer("ack"))
            assertEquals("ack", withTimeoutOrNull(timeout) { channel.receive().first().text() })
        }

    @Test
    fun production_driver_dual_stack_selects_the_ipv6_pair() =
        runTest {
            // Closes the coverage gap: exercise the PRODUCTION IceAgentDriver v6 gather + priority path
            // (nextInterfaceIndex + CandidatePreferencePolicy at gatherHost), not just the test IceDriver.
            val vnet = Vnets.flat()
            val binder = DatagramBinder { vnet.bind(it) }
            val clock: () -> Instant = { epoch + testScheduler.currentTime.milliseconds }
            val alice = driver(IceRole.Controlling, seed = 301, binder, backgroundScope, clock)
            val bob = driver(IceRole.Controlled, seed = 302, binder, backgroundScope, clock)
            alice.start()
            bob.start()
            alice.gatherHost("10.0.0.1", 4000)
            alice.gatherHost("2001:db8:a::1", 4000)
            bob.gatherHost("10.0.0.2", 5000)
            bob.gatherHost("2001:db8:a::2", 5000)
            connect(alice, bob)
            connect(bob, alice)
            assertNotNull(withTimeoutOrNull(timeout) { alice.awaitConnected() }, "alice ICE connected")
            assertNotNull(withTimeoutOrNull(timeout) { bob.awaitConnected() }, "bob ICE connected")
            val nominated = assertIs<IcePath.Nominated>(alice.path.value, "alice's path is a nominated pair")
            assertTrue(
                nominated.pair.local.address.ip is IpAddress.V6,
                "the production driver nominates the IPv6 pair, got ${nominated.pair.local.address.ip}",
            )
        }

    @Test
    fun application_data_from_an_address_ice_never_validated_is_dropped() =
        runTest {
            val vnet = Vnets.flat()
            val binder = DatagramBinder { vnet.bind(it) }
            val clock: () -> Instant = { epoch + testScheduler.currentTime.milliseconds }
            val alice = driver(IceRole.Controlling, seed = 401, binder, backgroundScope, clock)
            val bob = driver(IceRole.Controlled, seed = 402, binder, backgroundScope, clock)
            alice.start()
            bob.start()
            alice.gatherHost("10.0.0.1", 4000)
            bob.gatherHost("10.0.0.2", 5000)
            connect(alice, bob)
            connect(bob, alice)
            assertNotNull(withTimeoutOrNull(timeout) { bob.awaitConnected() }, "bob ICE connected")

            val stranger = vnet.bind(vnetAddress("10.0.0.66", 6666))
            stranger.send(textBuffer("stranger"), to = vnetAddress("10.0.0.2", 5000))
            testScheduler.advanceTimeBy(1.seconds)
            alice.appDataTransport().send(textBuffer("alice"))
            val first = withTimeoutOrNull(timeout) { bob.appDataTransport().receive() }
            assertEquals("alice", assertIs<IceDataReadResult.Received>(first).packet.text())
        }

    /** The peer may start DTLS as soon as its own check succeeded, which is before we nominated or even finished ours. */
    @Test
    fun application_data_right_behind_the_first_check_of_an_unsignaled_address_is_delivered() =
        runTest {
            val vnet = Vnets.flat()
            val clock: () -> Instant = { epoch + testScheduler.currentTime.milliseconds }
            val bob = driver(IceRole.Controlled, seed = 502, DatagramBinder { vnet.bind(it) }, backgroundScope, clock)
            bob.start()
            bob.gatherHost("10.0.0.2", 5000)
            // Bob knows Alice's credentials but none of her addresses: she is peer-reflexive to him.
            val alice = driver(IceRole.Controlling, seed = 501, DatagramBinder { vnet.bind(it) }, backgroundScope, clock)
            alice.start()
            alice.gatherHost("10.0.0.1", 4000)
            bob.setRemoteCredentials(alice.localCredentials)
            connect(alice, bob)
            assertNotNull(withTimeoutOrNull(timeout) { alice.awaitConnected() }, "alice ICE connected")
            alice.appDataTransport().send(textBuffer("early"))
            val first = withTimeoutOrNull(timeout) { bob.appDataTransport().receive() }
            assertEquals("early", assertIs<IceDataReadResult.Received>(first).packet.text())
        }

    private fun driver(
        role: IceRole,
        seed: Long,
        binder: DatagramBinder,
        scope: CoroutineScope,
        clock: () -> Instant,
    ): IceAgentDriver = IceAgentDriver(role, Random(seed), binder, scope, clock)

    // Scripted signaling: hand [from]'s credentials + candidates to [to] (the trickle seam, direct).
    private fun connect(
        to: IceAgentDriver,
        from: IceAgentDriver,
    ) {
        to.setRemoteCredentials(from.localCredentials)
        from.localCandidates.forEach { to.addRemoteCandidate(it) }
    }

    private suspend fun IceAgentDriver.awaitConnected(): IceConnectionState =
        state.first {
            when (it) {
                is IceConnectionState.Connected, is IceConnectionState.Completed -> true
                is IceConnectionState.Failed -> error("expected a connection, but ICE failed: ${it.reason}")
                else -> false
            }
        }

    private fun textBuffer(s: String): ReadBuffer {
        val bytes = s.encodeToByteArray()
        val buf = BufferFactory.managed().allocate(maxOf(1, bytes.size), ByteOrder.BIG_ENDIAN)
        for (b in bytes) buf.writeByte(b)
        buf.resetForRead()
        buf.setLimit(bytes.size)
        return buf
    }

    private fun ReadBuffer.text(): String {
        val out = StringBuilder()
        for (i in position() until limit()) out.append((get(i).toInt() and 0xFF).toChar())
        return out.toString()
    }

    /**
     * The content of a message this fixture sent as **binary** — [textBuffer] goes out through the
     * `ReadBuffer` send overload, which is `WebRTC Binary` (PPID 53). A [DataChannelPayload.Text] arrival
     * means the wrong PPID crossed the transport, so it fails by name rather than being coerced into a
     * string that would have compared equal and hidden it.
     */
    private fun DataChannelPayload.text(): String =
        when (this) {
            is DataChannelPayload.Binary -> bytes.text()
            is DataChannelPayload.Text -> fail("expected a Binary message, got Text(\"$text\")")
        }
}

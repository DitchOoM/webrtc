@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.webrtc

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.use
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.udp.bindUdp
import com.ditchoom.webrtc.ice.SharedPortNetwork
import com.ditchoom.webrtc.ice.ShownBy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.UdpSharedPort
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The address a datagram of a real socket carries is of another class than one a program writes down, and the two need not be equal as objects. A peer
 * is kept by its numbers: one that is written down here is the one a real datagram comes from, also at a port that is bound to both families, where
 * a system may write an IPv4 sender as an IPv6 address.
 */
class RealAddressTest {
    private val memory = BufferFactory.deterministic()

    private suspend fun CoroutineScope.bound(at: BindTo): AnyPeerDatagramChannel =
        ConnectionScope(this, TransportConfig.Default.withBufferFactory(memory)).bindUdp(at).getOrElse { throw AssertionError("$it") }

    private fun check(at: BindTo) =
        runBlocking {
            withTimeout(30.seconds) {
                val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
                val port = scope.bound(at)
                val network = SharedPortNetwork(UdpIceNetwork(memory), UdpSharedPort(port), memory, coroutineContext)
                val client = scope.bound(BindTo.loopback(LocalPort.Ephemeral))
                val server = SocketAddress(IpAddress("127.0.0.1"), Port(port.localAddress.port.number))
                val answers = Channel<Unit>(Channel.UNLIMITED)
                scope.launch { client.receiveEach { answers.trySend(Unit) } }

                /** One datagram of DTLS, and questions until it has been read: the answer to a question says that the port was read. */
                suspend fun sendAndSee(): Pair<Long, Long> {
                    val before = network.overflowed + network.strangers
                    memory.allocate(20.bytes).use { d ->
                        repeat(20) { d.writeByte(23) }
                        d.resetForRead()
                        client.send(server, d)
                    }
                    while (network.overflowed + network.strangers == before) {
                        StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, TransactionId(1u, 2u, 3u), memory).encode().use {
                            client.send(server, it)
                        }
                        answers.receive()
                    }
                    return network.overflowed to network.strangers
                }

                val session = network.enter()
                assertEquals(0L to 1L, sendAndSee(), "nobody has shown to be there")
                session.routes.shown(addressOf("127.0.0.1", client.localAddress.port.number), ShownBy.Check)
                // The session has no end open, so what is its own is counted as lost to it and not as a stranger's.
                assertEquals(1L to 1L, sendAndSee(), "the address that was written down is the sender's")
                session.close()
                assertEquals(1L to 2L, sendAndSee(), "and it is forgotten with the session")

                network.close()
                port.close()
                client.close()
                scope.coroutineContext.job.cancelAndJoin()
            }
        }

    @Test
    fun an_address_written_down_is_the_one_a_real_datagram_carries() = check(BindTo.loopback(LocalPort.Ephemeral))

    @Test
    fun also_at_a_port_of_both_families() = check(BindTo.Ephemeral)
}

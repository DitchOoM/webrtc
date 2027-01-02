@file:OptIn(InternalIoApi::class, ExperimentalDatagramApi::class, InternalSocketApi::class, InsecureTlsApi::class)

package com.ditchoom.webrtc

import com.ditchoom.address.Host
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeText
import com.ditchoom.datagramsim.NatProfile
import com.ditchoom.datagramsim.NatSite
import com.ditchoom.datagramsim.VirtualPort
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.readEach
import com.ditchoom.io.retainAll
import com.ditchoom.io.write
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.quiche.link.QuicClaim
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.quic.write
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.connectionScope
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.udp.ShareLimits
import com.ditchoom.udp.SharedPort
import com.ditchoom.udp.share
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.SendWay
import com.ditchoom.webrtc.ice.SharedPortNetwork
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A QUIC connection and a data channel through one port at each side, and so through one mapping of the client's NAT. The network and everything of
 * WebRTC's is on the test's clock and its one thread; QUIC has a thread and a clock of its own, which the test waits for.
 */
class SharedPortWithQuicTest {
    private val at = addressOf("203.0.113.1", 443)
    private val inside = addressOf("192.168.0.2", 5000)

    /** What `UdpSocket.bind` would answer. A send may come from QUIC's thread, and is made on the test's. */
    private class Bound(
        private val port: VirtualPort,
        private val test: TestScope,
    ) : AnyPeerDatagramChannel {
        override val localAddress: SocketAddress = port.local
        override val capabilities: DatagramCapabilities = DatagramCapabilities.None

        @Volatile
        override var isOpen: Boolean = true
            private set
        override val delivery: DatagramDelivery = DatagramDelivery.Raw
        override val maxPayload: ByteCount = port.maxPayload
        override val inARow = InlineRun()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep =
            if (port.next(handler)) ReceiveStep.Delivered else DatagramReceipt.Closed()

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            options: DatagramSendOptions,
        ): DatagramSend {
            if (!isOpen) return DatagramSend.Dropped.Closed
            if (payload.remaining() > maxPayload.inWholeBytes) return DatagramSend.Dropped.TooBig
            val copy = BufferFactory.Default.allocate(payload.remaining().bytes)
            for (i in payload.position() until payload.limit()) copy.writeByte(payload.get(i))
            copy.resetForRead()
            test.backgroundScope.launch { port.send(to, copy, SendWay.Default) }
            return DatagramSend.Sent
        }

        override fun close() {
            isOpen = false
            port.detach()
        }
    }

    private fun TestScope.shared(
        network: IceNetwork,
        at: TransportAddress,
    ): SharedPort<Pair<AnyPeerDatagramChannel, WebRtcPort>> =
        Bound(VirtualPort(network, at, BufferFactory.Default), this)
            .share(backgroundScope, ShareLimits.Default) { claim(QuicClaim) to claim(WebRtcClaim) }
            .getOrElse { throw AssertionError("$it") }

    private fun TestScope.webRtcOn(
        network: IceNetwork,
        port: WebRtcPort,
        gathering: IceGatheringPolicy,
    ): NativePeerConnection {
        val sessions = SharedPortNetwork(network, port.channel, BufferFactory.Default, backgroundScope.coroutineContext)
        untilTheEnd().coroutineContext.job.invokeOnCompletion { sessions.close() }
        return session(backgroundScope, sessions, gathering)
    }

    /** What QUIC waits for has a limit in real time, so it does not wait on the test's clock. */
    private suspend fun QuicConnection.echoed(text: String): String = withContext(Dispatchers.Default) { echo(text) }

    private suspend fun QuicConnection.echo(text: String): String =
        openStream {
            BufferFactory.deterministic().allocate(text.length.bytes).use { out ->
                out.writeText(text)
                out.resetForRead()
                send.write(out, SendEnd.Finish)
            }
            receive
                .retainAll(1.KiB)
                .getOrElse { throw AssertionError("$it") }
                .use { it.contiguous() }
                .use { it.readText(it.remaining()) }
        }.getOrElse { throw AssertionError("no stream: $it") }

    @Test
    fun aDataChannelAndAQuicConnectionAreOneMappingOfTheNat() =
        sessionTest(120.seconds) {
            val net = testNet()
            val nat = NatSite(net, addressOf("198.51.100.1", 0).ip, NatProfile.PortRestrictedCone, BufferFactory.Default)
            val server = shared(net, at)
            val client = shared(nat, inside)
            val certificate = assertIs<PeerCertificateSupport.Available>(Quiche.peerCertificates).mint()
            val options = QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped)

            connectionScope {
                val listener =
                    withContext(Dispatchers.Default) {
                        certificate.withIdentity {
                            bindQuic(
                                Quiche,
                                server.handles.first,
                                Alpn("echo"),
                                QuicTlsConfig.of(it),
                                QuicServerOptions.Default,
                            )
                        }
                    }.getOrElse { throw AssertionError("not serving: $it") }
                val serving =
                    launch(Dispatchers.Default) { listener.serve { acceptEachStream { if (this is QuicStream) readEach { write(this) } } } }
                val quic =
                    withContext(Dispatchers.Default) {
                        connectQuic(Quiche, client.handles.first, server.localAddress, Host("localhost"), Alpn("echo"), options)
                    }.getOrElse { throw AssertionError("not connected: $it") }
                assertEquals("quic", quic.echoed("quic"))

                val far = webRtcOn(net, server.handles.second, hostAt("203.0.113.1", 443))
                val near = webRtcOn(nat, client.handles.second, IceGatheringPolicy { GatherPlan(listOf(inside), listOf(at)) })
                backgroundScope.launch { far.hearAll(near.localIceCandidates) }
                backgroundScope.launch { near.hearAll(far.localIceCandidates) }
                backgroundScope.launch {
                    far.incomingDataChannels.receiveAsFlow().collect { c -> backgroundScope.launch { runCatching { c.echoAll() } } }
                }
                val channel = near.createDataChannel("chat").orFail()
                near.offerTo(far)
                far.answerTo(near)
                assertEquals("data", TwoPeers.echo(channel, "data"))
                assertEquals("quic again", quic.echoed("quic again"))
                assertEquals("data again", TwoPeers.echo(channel, "data again"))

                assertEquals(1, nat.mapped.size, "one mapping for both: ${nat.mapped}")
                assertTrue(net.everOpened.count { it.port == at.port } == 1, "and one socket at the server")
                near.close()
                far.close()
                assertEquals("quic goes on", quic.echoed("quic goes on"))
                serving.cancel()
            }
            certificate.close()
            server.close()
            client.close()
        }
}

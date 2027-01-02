@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.webrtc

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.use
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.udp.Cover
import com.ditchoom.udp.DatagramClaim
import com.ditchoom.udp.FirstBytes
import com.ditchoom.udp.bindUdp
import com.ditchoom.udp.share
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** An application's own port on this platform's sockets: three clients of WebRTC, another protocol beside them, and a stranger who asks for its address. */
class RealSharedPortTest {
    private val memory = SharedMemory()
    private val clientMemory = SharedMemory()

    /** A protocol whose datagrams begin with a byte that QUIC's might. */
    private object Other : DatagramClaim<AnyPeerDatagramChannel> {
        override val name: String = "other"
        override val covers: List<Cover> = listOf(Cover(FirstBytes.matching { it == 100 }))

        override fun handle(lane: AnyPeerDatagramChannel): AnyPeerDatagramChannel = lane
    }

    private fun webRtcOn(
        port: WebRtcPort,
        scope: CoroutineScope,
    ): WebRtcSupport =
        webRtc(scope) {
            ownStack {
                sockets = WebRtcSockets.On(port)
                bufferFactory = memory
            }
        }

    private suspend fun bound(scope: CoroutineScope): AnyPeerDatagramChannel =
        ConnectionScope(scope, TransportConfig.Default.withBufferFactory(memory))
            .bindUdp(BindTo.loopback(LocalPort.Ephemeral))
            .getOrElse { throw AssertionError("$it") }

    private suspend fun firstByteOfTheAnswer(
        to: SocketAddress,
        ask: AnyPeerDatagramChannel.() -> Unit,
        scope: CoroutineScope,
    ): Int {
        val socket = bound(scope)
        val answers = Channel<Int>(Channel.UNLIMITED)
        val reading =
            scope.launch {
                socket.receiveEach {
                    if (it.peer.ip == to.ip &&
                        it.peer.port == to.port
                    ) {
                        answers.trySend(it.payload.copy().use { b -> b.get(b.position()).toInt() })
                    }
                }
            }
        socket.ask()
        return withTimeout(10.seconds) { answers.receive() }.also {
            socket.close()
            reading.join()
        }
    }

    @Test
    fun a_webrtc_and_another_protocol_are_on_one_real_port() =
        runBlocking {
            withTimeout(60.seconds) {
                val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
                val socket = bound(scope)
                val shared =
                    socket
                        .share(
                            scope,
                            bufferFactory = memory,
                        ) { claim(Other) to claim(WebRtcClaim) }
                        .getOrElse { throw AssertionError("$it") }
                val (other, rtc) = shared.handles
                scope.launch { other.receiveEach { d -> d.payload.copy().use { other.send(d.peer, it) } } }
                val server = assertIs<WebRtcSupport.Available>(webRtcOn(rtc, scope)).webRtc
                assertEquals(WebRtcUnavailable.PortTaken, assertIs<WebRtcSupport.Unavailable>(webRtcOn(rtc, scope)).why)

                val network = UdpIceNetwork(clientMemory)
                val clients =
                    List(3) {
                        val far = server.peerConnection().orFail()
                        val near =
                            NativePeerConnection(
                                scope,
                                network,
                                IceGatheringPolicy { GatherPlan(listOf(addressOf("127.0.0.1", 0))) },
                                PureKotlinDtls(DtlsConfig(bufferFactory = clientMemory)),
                                PeerConnectionConfig.Default
                                    .withIce(IceConfig(bufferFactory = clientMemory))
                                    .withSctp(SctpConfig(bufferFactory = clientMemory)),
                            )
                        scope.launch { near.localIceCandidates.receiveAsFlow().collect { far.addIceCandidate(it).orFail() } }
                        scope.launch { far.localIceCandidates.receiveAsFlow().collect { near.addIceCandidate(it).orFail() } }
                        scope.launch {
                            far.incomingDataChannels.receiveAsFlow().collect { c ->
                                scope.launch { runCatching { c.echoAll() } }
                            }
                        }
                        val channel = near.createDataChannel("chat").orFail()
                        far.setRemoteDescription(near.setLocalDescription().orFail()).orFail()
                        near.setRemoteDescription(far.setLocalDescription().orFail()).orFail()
                        near to channel
                    }
                for ((i, client) in clients.withIndex()) assertEquals("client $i", TwoPeers.echo(client.second, "client $i"))
                for ((near, _) in clients) {
                    val path = assertIs<PeerConnectionState.Connected>(near.connectionState.value).path
                    val port =
                        assertIs<SelectedPath.Known>(path)
                            .pair.remote.address.port
                    assertEquals(socket.localAddress.port.number, port.toInt())
                }

                val hundred =
                    firstByteOfTheAnswer(socket.localAddress, {
                        memory.allocate(4.bytes).use { b ->
                            b.writeInt(100 shl 24)
                            b.resetForRead()
                            send(socket.localAddress, b)
                        }
                    }, scope)
                assertEquals(100, hundred)
                val answered =
                    firstByteOfTheAnswer(socket.localAddress, {
                        StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, TransactionId(1u, 2u, 3u), memory).encode().use {
                            send(socket.localAddress, it)
                        }
                    }, scope)
                assertEquals(1, answered, "a success response")

                clients.forEach { it.first.close() }
                server.close()
                assertTrue(socket.isOpen, "the port is the application's")
                shared.close()
                network.close()
                scope.coroutineContext.job.cancelAndJoin()
                memory.awaitAllBack()
                clientMemory.awaitAllBack()
                memory.assertAllBack()
                clientMemory.assertAllBack()
            }
        }
}

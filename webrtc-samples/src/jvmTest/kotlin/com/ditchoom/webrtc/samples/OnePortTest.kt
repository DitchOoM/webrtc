@file:OptIn(ExperimentalHttpApi::class, ExperimentalIoApi::class, ExperimentalDatagramApi::class, InsecureTlsApi::class)

package com.ditchoom.webrtc.samples

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Status
import com.ditchoom.http.h3.client.connectHttp3
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.trust.PeerCertificateSupport
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.udp.bindUdp
import com.ditchoom.udp.share
import com.ditchoom.webrtc.Description
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.WebRtcClaim
import com.ditchoom.webrtc.WebRtcSockets
import com.ditchoom.webrtc.WebRtcSupport
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.send
import com.ditchoom.webrtc.webRtc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The server of the README, over this host's own sockets: a request over HTTP/3 and then a data channel, both to its one port. */
class OnePortTest {
    @Test
    fun aClientPostsItsOfferAndOpensAChannelToTheSamePort() =
        runBlocking(Dispatchers.Default) {
            withTimeout(60.seconds) {
                val certificate = assertIs<PeerCertificateSupport.Available>(Quiche.peerCertificates).mint()
                val serving = CompletableDeferred<Port>()
                val server =
                    launch {
                        certificate
                            .withIdentity {
                                serveOnePort(
                                    BindTo.loopback(LocalPort.Ephemeral),
                                    QuicTlsConfig.of(it),
                                ) { serving.complete(it) }
                            }.getOrElse { throw AssertionError("not serving: $it") }
                    }
                val port = serving.await()
                val http =
                    connectHttp3(
                        Quiche,
                        Origin.Https("localhost", port),
                        QuicClientOptions.Default.withCertificateCheck(CertificateCheck.Skipped),
                    ) {
                        echoed(port, this@withTimeout) { offer ->
                            BufferFactory.Default.allocate(offer.length.bytes).use { body ->
                                body.writeText(offer)
                                body.resetForRead()
                                val response = request(Method.Post, Authority("localhost"), RequestTarget("/offer")) { write(body) }
                                assertEquals(Status.Ok, response.status)
                                response.body
                                    .retainAll(64.KiB)
                                    .getOrElse { throw AssertionError("$it") }
                                    .use { it.contiguous() }
                                    .use { it.readText(it.remaining()) }
                                    .also { response.close() }
                            }
                        }
                    }
                assertEquals("echo: over one port", http.getOrElse { throw AssertionError("not connected: $it") })
                server.cancelAndJoin()
                certificate.close()
            }
        }

    /** A client that is on loopback as well, which a port of its own says. It learns its address from the server. */
    private suspend fun echoed(
        port: Port,
        scope: CoroutineScope,
        post: suspend (String) -> String,
    ): String =
        bindUdp(BindTo.loopback(LocalPort.Ephemeral)) {
            val shared = share(scope) { claim(WebRtcClaim) }.getOrElse { throw AssertionError("$it") }
            val support =
                webRtc(scope) {
                    iceServers = listOf(IceServer("stun:127.0.0.1:${port.number}"))
                    ownStack { sockets = WebRtcSockets.On(shared.handles) }
                }
            val webRtc = assertIs<WebRtcSupport.Available>(support).webRtc
            val pc = webRtc.peerConnection().orFail()
            val chat = pc.createDataChannel("chat").orFail()
            val offer =
                pc
                    .setLocalDescriptionWithCandidates()
                    .orFail()
                    .description.sdp
            val answer = post(offer)
            val ports = answer.lines().filter { it.startsWith("a=candidate:") }.map { it.split(' ')[5] }
            assertTrue(ports.isNotEmpty() && ports.all { it == "${port.number}" }, "the server offers its one port: $ports")
            pc.setRemoteDescription(Description.Answer(answer)).orFail()
            chat.send("over one port").orFail()
            val message = CompletableDeferred<String>()
            scope.launch { chat.receiveEach { if (it is ReceivedMessage.Text) message.complete(it.text) } }
            message.await().also { webRtc.close() }
        }.getOrElse { throw AssertionError("no port: $it") }
}

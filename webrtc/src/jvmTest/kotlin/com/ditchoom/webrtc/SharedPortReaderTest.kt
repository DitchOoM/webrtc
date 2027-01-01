@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.webrtc

import com.ditchoom.address.BindTo
import com.ditchoom.address.LocalPort
import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.bindUdp
import com.ditchoom.udp.share
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** An application may hold every thread of `Dispatchers.Default`, and the connections on its port go on. */
class SharedPortReaderTest {
    private val memory = SharedMemory()
    private val clientMemory = SharedMemory()

    @Test
    fun anEchoComesBackWhileEveryThreadOfDefaultIsHeld() =
        runBlocking {
            withTimeout(60.seconds) {
                val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
                val port =
                    ConnectionScope(scope, TransportConfig.Default.withBufferFactory(memory))
                        .bindUdp(BindTo.loopback(LocalPort.Ephemeral))
                        .getOrElse { throw AssertionError("$it") }
                        .share(scope, bufferFactory = memory) { claim(WebRtcClaim) }
                        .getOrElse { throw AssertionError("$it") }
                val support =
                    webRtc(scope) {
                        ownStack {
                            sockets = WebRtcSockets.On(port.handles)
                            bufferFactory = memory
                        }
                    }
                val server = assertIs<WebRtcSupport.Available>(support).webRtc
                val network = UdpIceNetwork(clientMemory)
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
                scope.launch { far.incomingDataChannels.receiveAsFlow().collect { c -> scope.launch { runCatching { c.echoAll() } } } }
                val channel = near.createDataChannel("chat").orFail()
                far.setRemoteDescription(near.setLocalDescription().orFail()).orFail()
                near.setRemoteDescription(far.setLocalDescription().orFail()).orFail()
                assertEquals("before", TwoPeers.echo(channel, "before"))

                val release = CountDownLatch(1)
                try {
                    val held = CountDownLatch(DEFAULT_THREADS)
                    repeat(DEFAULT_THREADS) {
                        launch(Dispatchers.Default) {
                            held.countDown()
                            release.await(BOUND, TimeUnit.SECONDS)
                        }
                    }
                    assertTrue(held.await(10, TimeUnit.SECONDS), "${held.count} of $DEFAULT_THREADS threads are not held")
                    assertEquals("meanwhile", withTimeout(10.seconds) { TwoPeers.echo(channel, "meanwhile") })
                } finally {
                    release.countDown()
                }
                near.close()
                server.close()
                port.close()
                network.close()
                scope.coroutineContext.job.cancelAndJoin()
                memory.awaitAllBack()
                clientMemory.awaitAllBack()
                memory.assertAllBack()
                clientMemory.assertAllBack()
            }
        }

    private companion object {
        /** As kotlinx.coroutines has them when no property says otherwise. */
        val DEFAULT_THREADS = maxOf(2, Runtime.getRuntime().availableProcessors())

        /** Seconds, longer than all other waits of the test together. */
        const val BOUND = 60L
    }
}

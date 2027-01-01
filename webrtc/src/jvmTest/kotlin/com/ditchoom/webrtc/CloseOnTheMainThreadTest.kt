package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.networkBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertIs

/** An application whose scope is its main thread's, which it blocks until its connections are closed: in Android's `onDestroy`, for example. */
class CloseOnTheMainThreadTest {
    private fun closedBy(close: suspend (WebRtc, PeerConnection, PeerConnection) -> Unit) {
        val memory = SharedMemory()
        val main = Executors.newSingleThreadExecutor()
        try {
            val scope = CoroutineScope(Job() + main.asCoroutineDispatcher())
            val webRtc =
                webRtcOver(
                    UdpIceNetwork(networkBuffer()),
                    scope,
                    { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf("127.0.0.1", 0))) } },
                ) { ownStack { bufferFactory = memory } }
            val a = webRtc.peerConnection().orFail()
            val b = webRtc.peerConnection().orFail()
            runBlocking {
                scope.launch { for (c in a.localIceCandidates) b.addIceCandidate(c).orFail() }
                scope.launch { for (c in b.localIceCandidates) a.addIceCandidate(c).orFail() }
                val chat = a.createDataChannel("chat").orFail()
                b.setRemoteDescription(a.setLocalDescription().orFail()).orFail()
                a.setRemoteDescription(b.setLocalDescription().orFail()).orFail()
                chat.state.first { it is DataChannelState.Open }
            }
            main.submit { runBlocking { close(webRtc, a, b) } }.get(20, TimeUnit.SECONDS)
            memory.assertAllBack()
            assertIs<PeerConnectionState.Closed>(a.connectionState.value)
            assertIs<PeerConnectionState.Closed>(b.connectionState.value)
            scope.coroutineContext[Job]!!.cancel()
        } finally {
            main.shutdownNow()
        }
    }

    @Test
    fun eachConnection() =
        closedBy { _, a, b ->
            a.close()
            b.close()
        }

    @Test
    fun allOfThem() = closedBy { webRtc, _, _ -> webRtc.close() }
}

package com.ditchoom.webrtc

import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.send
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Two sessions whose scope is the main thread's, as an application's view model has it, over real sockets. The thread's policy makes any
 * use of the network on it an exception, which is what an application's main thread has by default.
 */
class MainThreadSessionTest {
    private object Main : CoroutineDispatcher() {
        private val handler = Handler(Looper.getMainLooper())

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            handler.post(block)
        }
    }

    private fun session(scope: CoroutineScope) =
        NativePeerConnection(scope, UdpIceNetwork(), IceGatheringPolicy { GatherPlan(listOf(addressOf("127.0.0.1", 0))) })

    @Test
    fun aSessionOnTheMainThreadConnectsAndEchoesWithoutTouchingTheNetworkThere() =
        runBlocking {
            withTimeout(60.seconds) {
                withContext(Main) {
                    val before = StrictMode.getThreadPolicy()
                    StrictMode.setThreadPolicy(
                        StrictMode.ThreadPolicy
                            .Builder()
                            .detectNetwork()
                            .penaltyDeathOnNetwork()
                            .build(),
                    )
                    val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
                    try {
                        echo(scope)
                    } finally {
                        scope.coroutineContext.job.cancelAndJoin()
                        StrictMode.setThreadPolicy(before)
                    }
                }
            }
        }

    private suspend fun echo(scope: CoroutineScope) {
        val alice = session(scope)
        val bob = session(scope)
        scope.launch { alice.localIceCandidates.receiveAsFlow().collect { bob.addIceCandidate(it) } }
        scope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it) } }
        val chat = alice.createDataChannel(DataChannelConfig(label = "main"))
        val offer = alice.createOffer().sdp
        alice.setLocalDescription(SdpType.Offer, offer)
        bob.setRemoteDescription(SdpType.Offer, offer)
        val answer = bob.createAnswer().sdp
        bob.setLocalDescription(SdpType.Answer, answer)
        alice.setRemoteDescription(SdpType.Answer, answer)
        val settled = alice.connectionState.first { it is PeerConnectionState.Connected || it is PeerConnectionState.Failed }
        assertIs<PeerConnectionState.Connected>(settled, "$settled")
        chat.send("ping")
        assertEquals(
            "ping",
            bob.incomingDataChannels
                .first()
                .receive()
                .first()
                .contentAsString(),
        )
        alice.close()
        bob.close()
    }
}

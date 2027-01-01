package com.ditchoom.webrtc

import android.os.Handler
import android.os.Looper
import android.os.StrictMode
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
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
 * use of the network and of files on it an exception: the first is what an application's main thread has by default, the second what a careful
 * one adds.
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

    /** As an application gets it, and nothing of this library's inside. */
    private fun webRtcOn(
        scope: CoroutineScope,
        memory: SharedMemory,
    ): WebRtc =
        assertIs<WebRtcSupport.Available>(
            webRtc(scope) {
                ownStack {
                    hostNames = HostNames.ResolvedOnly
                    bufferFactory = memory
                }
            },
        ).webRtc

    @Test
    fun aSessionOnTheMainThreadConnectsAndEchoesWithoutTouchingTheNetworkThere() =
        runBlocking {
            withTimeout(60.seconds) {
                withContext(Main) {
                    assertEquals(1, 1) // kotlin.test looks for its asserter in the files of the test
                    val before = StrictMode.getThreadPolicy()
                    StrictMode.setThreadPolicy(
                        StrictMode.ThreadPolicy
                            .Builder()
                            .detectNetwork()
                            .detectDiskReads()
                            .detectDiskWrites()
                            .penaltyDeath()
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
        val memory = SharedMemory()
        val webRtc = webRtcOn(scope, memory)
        val alice = webRtc.peerConnection().orFail()
        val bob = webRtc.peerConnection().orFail()
        scope.launch { alice.localIceCandidates.receiveAsFlow().collect { bob.addIceCandidate(it).orFail() } }
        scope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it).orFail() } }
        val chat = alice.createDataChannel(DataChannelConfig(label = "main")).orFail()
        bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
        alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()
        val settled = alice.connectionState.first { it is PeerConnectionState.Connected || it is PeerConnectionState.Failed }
        assertIs<PeerConnectionState.Connected>(settled, "$settled")
        chat.send("ping").orFail()
        assertEquals("ping", bob.incomingDataChannels.receive().nextText())
        webRtc.close()
        memory.assertAllBack()
    }
}

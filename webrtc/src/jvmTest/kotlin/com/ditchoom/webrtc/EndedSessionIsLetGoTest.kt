package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The scope keeps what nobody has read of a session that its peer ended, for whoever still reads it, and not the session. The watchdog only ends a
 * test that hangs.
 */
class EndedSessionIsLetGoTest {
    private suspend fun endedWithAMessageUnread(
        webRtc: WebRtc,
        scope: CoroutineScope,
    ): WeakReference<PeerConnection> {
        val alice = webRtc.peerConnection()
        val bob = webRtc.peerConnection()
        val signalling = CoroutineScope(scope.coroutineContext + Job(scope.coroutineContext.job))
        signalling.launch { for (c in alice.localIceCandidates) bob.addIceCandidate(c) }
        signalling.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c) }
        val chat = alice.createDataChannel("chat")
        bob.setRemoteDescription(alice.setLocalDescription())
        alice.setRemoteDescription(bob.setLocalDescription())
        chat.send("unread")
        alice.close()
        bob.connectionState.first { it is PeerConnectionState.Closed }
        signalling.coroutineContext.job.cancelAndJoin()
        return WeakReference(bob)
    }

    @Test
    fun theCollectorTakesIt() =
        runBlocking {
            withTimeout(60.seconds) {
                val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
                val oneAddress = OwnStackGathering { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf("127.0.0.1", 0))) } }
                val memory = SharedMemory()
                val webRtc = webRtcOver(UdpIceNetwork(), scope, oneAddress) { ownStack { bufferFactory = memory } }
                val bob = endedWithAMessageUnread(webRtc, scope)
                while (bob.get() != null) {
                    System.gc()
                    delay(10.milliseconds)
                }
                webRtc.close()
                memory.assertAllBack()
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
}

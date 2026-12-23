package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** [WebRtc.close] returns when what its connections shared is given back as well, and not before. */
class CloseWaitsForTheNetworkTest {
    @Test
    fun itReturnsWhenTheNetworkHasGivenBackItsMemory() =
        sessionTest {
            val asked = CompletableDeferred<Unit>()
            val isBack = CompletableDeferred<Unit>()
            val net = testNet()
            val slow =
                object : IceNetwork by net {
                    override suspend fun closeAndWait() {
                        asked.complete(Unit)
                        isBack.await()
                    }
                }
            // A scope of its own: what waits here is no session's.
            val scope = backgroundScope + Job(backgroundScope.coroutineContext.job)
            val webRtc = webRtcIn(slow, scope, { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 0))) } })
            val pc = webRtc.peerConnection()
            val closing = async { webRtc.close() }
            asked.await()
            assertEquals(PeerConnectionState.Closed(Side.Here), pc.connectionState.value, "the connections come first")
            testScheduler.runCurrent()
            assertFalse(closing.isCompleted, "the network still holds memory")
            isBack.complete(Unit)
            closing.await()
        }
}

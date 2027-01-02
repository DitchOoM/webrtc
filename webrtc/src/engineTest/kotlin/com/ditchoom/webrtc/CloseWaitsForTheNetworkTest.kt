@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc

import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.shutdownReportOf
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
import kotlin.time.Duration.Companion.seconds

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
                    override suspend fun close(how: Shutdown): ShutdownReport {
                        asked.complete(Unit)
                        isBack.await()
                        return ShutdownReport.Clean.Confirmed
                    }
                }
            // A scope of its own: what waits here is no session's.
            val scope = backgroundScope + Job(backgroundScope.coroutineContext.job)
            val webRtc = webRtcIn(slow, scope, { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 0))) } })
            val pc = webRtc.peerConnection().orFail()
            val closing = async { webRtc.close() }
            asked.await()
            assertEquals(PeerConnectionState.Closed(Side.Here), pc.connectionState.value, "the connections come first")
            testScheduler.runCurrent()
            assertFalse(closing.isCompleted, "the network still holds memory")
            isBack.complete(Unit)
            closing.await()
        }

    private object AThread : Unfinished {
        override val at = Where.Link("webrtc")
        override val why = UnfinishedWhy.LimitReached

        override fun describe(out: FactWriter) = Unit
    }

    /** A caller that is about to close its pool hears when it must not, and asked again, when it may. */
    @Test
    fun whatTheNetworkLeftIsTheAnswer() =
        sessionTest {
            val late = shutdownReportOf(listOf(AThread))
            val asked = ArrayList<Shutdown>()
            val net = testNet()
            val stuck =
                object : IceNetwork by net {
                    override suspend fun close(how: Shutdown): ShutdownReport {
                        asked += how
                        return if (asked.size == 1) late else net.close(how)
                    }
                }
            val scope = backgroundScope + Job(backgroundScope.coroutineContext.job)
            val webRtc = webRtcIn(stuck, scope, { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 0))) } })
            assertEquals(late, webRtc.close(Shutdown.Graceful(3.seconds)))
            assertEquals(
                handedOver(),
                webRtc.close(Shutdown.Immediate),
                "the memory is back, and nobody claims that the last bytes arrived",
            )
            assertEquals<List<Shutdown>>(listOf(Shutdown.Graceful(3.seconds), Shutdown.Immediate), asked)
        }
}

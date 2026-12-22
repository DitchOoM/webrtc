package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.MdnsAdvertiser
import com.ditchoom.webrtc.ice.MdnsResolver
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a session runs beside its loop ends with it, and what the application's own code throws there does not reach its scope. */
class SessionHelpersTest {
    private class App(
        test: TestScope,
    ) {
        val job = Job(test.coroutineContext.job)
        val scope = CoroutineScope(test.coroutineContext + job)

        fun assertUntouched() {
            assertTrue(job.isActive, "the application's scope goes on")
            assertEquals(0, job.children.count(), "and nothing of the session is left in it")
        }
    }

    private suspend fun NativePeerConnection.start() = setLocalDescription(SdpType.Offer, createOffer())

    @Test
    fun aMonitorThatIsStillWatchingEndsWithClose() =
        runTest {
            val app = App(this)
            val monitor =
                object : NetworkMonitor {
                    override fun interfaces(): List<LocalInterface> = emptyList()

                    override val changes: Flow<List<LocalInterface>> = flow { awaitCancellation() }
                }
            val config = PeerConnectionConfig.Default.withIceRestartPolicy(IceRestartPolicy.OnNetworkChange(monitor))
            val pc = NativePeerConnection(app.scope, testNet(), hostAt(ALICE, 4000), config = config)
            pc.start()
            testScheduler.runCurrent()
            pc.close()
            testScheduler.runCurrent()
            app.assertUntouched()
            app.job.cancel()
        }

    @Test
    fun aPlanThatIsStillBeingMadeEndsWithClose() =
        runTest {
            val app = App(this)
            val pc = NativePeerConnection(app.scope, testNet(), IceGatheringPolicy { awaitCancellation() })
            pc.start()
            testScheduler.runCurrent()
            pc.close()
            testScheduler.runCurrent()
            app.assertUntouched()
            app.job.cancel()
        }

    /** A time limit of the application's own is a cancellation too, and must not pass for the session's end. */
    @Test
    fun aPlanThatRunsIntoItsOwnTimeLimitIsAFailedPlan() =
        runTest {
            val app = App(this)
            val pc = NativePeerConnection(app.scope, testNet(), IceGatheringPolicy { withTimeout(50) { awaitCancellation() } })
            pc.start()
            assertEquals(PeerConnectionFailureReason.Ice(IceFailureReason.NoLocalCandidates), TwoPeers.failed(pc))
            pc.close()
            testScheduler.runCurrent()
            app.assertUntouched()
            app.job.cancel()
        }

    @Test
    fun aNameLookupThatThrowsIsReportedAndTheSessionGoesOn() =
        runTest {
            val app = App(this)
            val config = PeerConnectionConfig.Default.withMdnsResolver(MdnsResolver { error("no responder") })
            val net = testNet()
            val pc = NativePeerConnection(app.scope, net, hostAt(ALICE, 4000), config = config)
            val bob = NativePeerConnection(backgroundScope, net, hostAt(BOB, 5000))
            pc.addIceCandidate("candidate:1 1 udp 2130706431 0f0f0f0f-0000-4000-8000-000000000000.local 5000 typ host")
            pc.offerTo(bob)
            bob.answerTo(pc)
            testScheduler.runCurrent()
            assertTrue(app.job.isActive)
            assertTrue("no responder" in pc.diagnostics.first().toString())
            pc.close()
            testScheduler.runCurrent()
            app.assertUntouched()
            app.job.cancel()
        }

    @Test
    fun anAdvertiserThatThrowsIsReportedAndTheAddressIsNotToldInstead() =
        runTest {
            val app = App(this)
            val config =
                PeerConnectionConfig.Default.withMdnsAdvertising(
                    MdnsAdvertisePolicy.Advertise(MdnsAdvertiser { error("no group") }),
                )
            val pc = NativePeerConnection(app.scope, testNet(), hostAt(ALICE, 4000), config = config)
            val told = ArrayList<String>()
            backgroundScope.launchCollect(pc, told)
            pc.start()
            testScheduler.runCurrent()
            assertTrue(app.job.isActive)
            assertTrue("no group" in pc.diagnostics.first().toString())
            assertEquals(emptyList(), told)
            pc.close()
            testScheduler.runCurrent()
            app.assertUntouched()
            app.job.cancel()
        }

    @Test
    fun everyCallOnAClosedConnectionSaysThatItIsClosed() =
        runTest {
            val scope = Job(coroutineContext.job)
            val closed = NativePeerConnection(backgroundScope, testNet(), hostAt(ALICE, 4000))
            closed.close()
            // Its scope ended it, nobody called close().
            val ended = NativePeerConnection(CoroutineScope(coroutineContext + scope), testNet(), hostAt(ALICE, 4000))
            val offer = ended.createOffer()
            ended.setLocalDescription(SdpType.Offer, offer)
            scope.cancel()
            testScheduler.runCurrent()
            for (pc in listOf(closed, ended)) {
                val calls =
                    listOf<suspend () -> Unit>(
                        { pc.createOffer() },
                        { pc.createAnswer() },
                        { pc.setLocalDescription(SdpType.Offer, offer) },
                        { pc.setRemoteDescription(SdpType.Offer, offer) },
                        { pc.setLocalDescription(SdpType.Rollback, "") },
                        { pc.addIceCandidate("candidate:1 1 udp 2130706431 10.0.0.2 5000 typ host") },
                        { pc.createDataChannel() },
                    )
                for (call in calls) assertIs<JsepError.SessionClosed>(assertFailsWith<JsepStateException> { call() }.error)
                pc.restartIce() // the W3C lets it be called, and it does nothing
                assertEquals(SignalingState.Closed, pc.signalingState.value)
                assertEquals(PeerConnectionState.Closed, pc.connectionState.value)
                pc.close()
            }
        }
}

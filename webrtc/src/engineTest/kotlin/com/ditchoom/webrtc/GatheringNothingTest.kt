package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.send
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A session with no local end left, and none to come, says so instead of staying in Connecting. */
class GatheringNothingTest {
    private val noEnds = PeerConnectionState.Failed(PeerConnectionFailureReason.Ice(IceFailureReason.NoLocalCandidates))

    private suspend fun outcome(pc: NativePeerConnection): PeerConnectionState =
        withTimeout(120_000) { pc.connectionState.first { it is PeerConnectionState.Failed || it is PeerConnectionState.Connected } }

    @Test
    fun aPolicyThatThrowsFailsTheSessionAndNotTheApplicationsScope() =
        runTest {
            val app = CoroutineScope(coroutineContext + Job(coroutineContext.job))
            val pc = NativePeerConnection(app, testNet(), IceGatheringPolicy { error("no such interface") })
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().sdp)
            assertEquals(noEnds, outcome(pc))
            assertEquals(0, currentTime)
            assertIs<SessionDiagnostic.GatheringFailed>(pc.diagnostics.first())
            assertTrue(app.coroutineContext.job.isActive)
            app.coroutineContext.job.cancelAndJoin()
        }

    @Test
    fun aPlanNoneOfWhoseAddressesCanBeOpenedFailsTheSession() =
        runTest {
            val net = testNet()
            net.refuses = { true }
            val pc = NativePeerConnection(backgroundScope, net, hostAt("10.0.0.1", 4000))
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().sdp)
            assertEquals(noEnds, outcome(pc))
            assertEquals(0, currentTime)
        }

    @Test
    fun anEmptyPlanFailsTheSession() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), IceGatheringPolicy { GatherPlan(emptyList()) })
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().sdp)
            assertEquals(noEnds, outcome(pc))
        }

    @Test
    fun losingEveryEndBeforeThereIsAPairFailsTheSessionAndLosingOneOfTwoDoesNot() =
        runTest {
            val net = testNet()
            val two = IceGatheringPolicy { GatherPlan(listOf(addressOf("10.0.0.1", 4000), addressOf("10.0.0.1", 4001))) }
            val pc = NativePeerConnection(backgroundScope, net, two)
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().sdp)
            pc.candidateLines.first()
            net.takeDown(addressOf("10.0.0.1", 4000))
            testScheduler.runCurrent()
            assertEquals(PeerConnectionState.Connecting, pc.connectionState.value)
            net.takeDown(addressOf("10.0.0.1", 4001))
            assertEquals(noEnds, outcome(pc))
        }

    private fun TestScope.pair(
        net: com.ditchoom.datagramsim.VirtualIceNetwork,
        alicesPolicy: IceGatheringPolicy,
    ): Pair<NativePeerConnection, NativePeerConnection> {
        val alice = NativePeerConnection(backgroundScope, net, alicesPolicy)
        val bob = NativePeerConnection(backgroundScope, net, GenerationalGathering("10.0.0.2", 5000))
        backgroundScope.launch { alice.localIceCandidates.receiveAsFlow().collect { bob.addIceCandidate(it) } }
        backgroundScope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it) } }
        return alice to bob
    }

    private suspend fun negotiate(
        offerer: NativePeerConnection,
        answerer: NativePeerConnection,
    ) {
        val offer = offerer.createOffer().sdp
        offerer.setLocalDescription(SdpType.Offer, offer)
        answerer.setRemoteDescription(SdpType.Offer, offer)
        val answer = answerer.createAnswer().sdp
        answerer.setLocalDescription(SdpType.Answer, answer)
        offerer.setRemoteDescription(SdpType.Answer, answer)
    }

    /** Alice's plans: her port in the first generation, nothing in the second, a port again in the third. */
    private class NothingTheSecondTime : IceGatheringPolicy {
        private var asked = 0

        override suspend fun plan(): GatherPlan {
            asked++
            return GatherPlan(if (asked == 2) emptyList() else listOf(addressOf("10.0.0.1", 4000 + asked)))
        }
    }

    @Test
    fun aRestartThatGathersNothingKeepsTheOldPairWorkingForAWhileThenFailsAndAnotherRestartMendsIt() =
        runTest {
            val net = testNet()
            val (alice, bob) = pair(net, NothingTheSecondTime())
            backgroundScope.launch {
                bob.incomingDataChannels.receiveAsFlow().collect { c ->
                    launch { c.receive().collect { c.send(it) } }
                }
            }
            negotiate(alice, bob)
            assertIs<PeerConnectionState.Connected>(outcome(alice))
            val channel = alice.createDataChannel(DataChannelConfig(label = "x"))

            alice.restartIce()
            negotiate(alice, bob)
            alice.connectionState.first { it is PeerConnectionState.Restarting }
            channel.send(DataChannelPayload.Text("during"))
            assertEquals("during", channel.receive().first().contentAsString(), "the old pair still carries data")
            assertEquals(noEnds, withTimeout(120_000) { alice.connectionState.first { it is PeerConnectionState.Failed } })
            assertEquals(
                com.ditchoom.webrtc.ice
                    .IceConfig()
                    .establishmentTimeout.inWholeMilliseconds,
                currentTime,
            )

            alice.restartIce()
            negotiate(alice, bob)
            alice.connectionState.first { it is PeerConnectionState.Connected }
            channel.send(DataChannelPayload.Text("after"))
            assertEquals("after", channel.receive().first().contentAsString())
        }
}

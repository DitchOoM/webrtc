package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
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
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A session with no local end left, and none to come, says so instead of staying in Connecting. */
class GatheringNothingTest {
    private val noEnds = PeerConnectionState.Lost(PeerConnectionFailureReason.Ice(IceFailureReason.NoLocalCandidates))

    private suspend fun outcome(pc: NativePeerConnection): PeerConnectionState =
        withTimeout(120_000) { pc.connectionState.first { it is PeerConnectionState.Lost || it is PeerConnectionState.Connected } }

    @Test
    fun aPolicyThatThrowsFailsTheSessionAndNotTheApplicationsScope() =
        sessionTest {
            val app = CoroutineScope(coroutineContext + Job(coroutineContext.job))
            val pc = session(app, testNet(), IceGatheringPolicy { error("no such interface") })
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().orFail().sdp).orFail()
            assertEquals(noEnds, outcome(pc))
            assertEquals(0, currentTime)
            assertIs<SessionDiagnostic.GatheringFailed>(pc.diagnostics.first())
            assertTrue(app.coroutineContext.job.isActive)
            app.coroutineContext.job.cancelAndJoin()
        }

    @Test
    fun aPlanNoneOfWhoseAddressesCanBeOpenedFailsTheSession() =
        sessionTest {
            val net = testNet()
            net.refuses = { true }
            val pc = session(backgroundScope, net, hostAt("10.0.0.1", 4000))
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().orFail().sdp).orFail()
            assertEquals(noEnds, outcome(pc))
            assertEquals(5_000, currentTime, "an address the system has may be one that it lets nobody use yet")
        }

    @Test
    fun anEmptyPlanFailsTheSession() =
        sessionTest {
            val pc = session(backgroundScope, testNet(), IceGatheringPolicy { GatherPlan(emptyList()) })
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().orFail().sdp).orFail()
            assertEquals(noEnds, outcome(pc))
        }

    @Test
    fun losingEveryEndBeforeThereIsAPairFailsTheSessionAndLosingOneOfTwoDoesNot() =
        sessionTest {
            val net = testNet()
            val two = IceGatheringPolicy { GatherPlan(listOf(addressOf("10.0.0.1", 4000), addressOf("10.0.0.1", 4001))) }
            val pc = session(backgroundScope, net, two)
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().orFail().sdp).orFail()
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
        val alice = session(backgroundScope, net, alicesPolicy)
        val bob = session(backgroundScope, net, GenerationalGathering("10.0.0.2", 5000))
        backgroundScope.launch { alice.localIceCandidates.receiveAsFlow().collect { bob.addIceCandidate(it).orFail() } }
        backgroundScope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it).orFail() } }
        return alice to bob
    }

    private suspend fun negotiate(
        offerer: NativePeerConnection,
        answerer: NativePeerConnection,
    ) {
        val offer = offerer.createOffer().orFail().sdp
        offerer.setLocalDescription(SdpType.Offer, offer).orFail()
        answerer.setRemoteDescription(SdpType.Offer, offer).orFail()
        val answer = answerer.createAnswer().orFail().sdp
        answerer.setLocalDescription(SdpType.Answer, answer).orFail()
        offerer.setRemoteDescription(SdpType.Answer, answer).orFail()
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
    fun aRestartThatGathersNothingLeavesTheConnectionOnThePairItHadAndAnotherRestartMovesIt() =
        sessionTest {
            val net = testNet()
            val (alice, bob) = pair(net, NothingTheSecondTime())
            backgroundScope.launch {
                bob.incomingDataChannels.receiveAsFlow().collect { c ->
                    launch { c.echoAll() }
                }
            }
            negotiate(alice, bob)
            assertIs<PeerConnectionState.Connected>(outcome(alice))
            val channel = alice.createDataChannel(DataChannelConfig(label = "x")).orFail()

            alice.restartIce()
            negotiate(alice, bob)
            val before = (alice.connectionState.first { it is PeerConnectionState.Restarting } as PeerConnectionState.Restarting).path
            channel.send("during").orFail()
            assertEquals("during", channel.nextText(), "the old pair still carries data")
            val found = withTimeout(120_000) { alice.connectionState.first { it !is PeerConnectionState.Restarting } }
            assertEquals(before, assertIs<PeerConnectionState.Connected>(found).path)
            assertEquals(
                com.ditchoom.webrtc.ice
                    .IceConfig()
                    .establishmentTimeout.inWholeMilliseconds,
                currentTime,
            )

            channel.send("later").orFail()
            assertEquals("later", channel.nextText())

            alice.restartIce()
            negotiate(alice, bob)
            val moved = alice.connectionState.first { it is PeerConnectionState.Connected && it.path != before }
            assertIs<PeerConnectionState.Connected>(moved)
            channel.send("after").orFail()
            assertEquals("after", channel.nextText())
        }
}

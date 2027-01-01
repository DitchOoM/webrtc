package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A relay the server grants after the session stopped wanting it goes back to the server. */
class RelayGivenBackTest {
    private val turn = addressOf("10.0.0.91", 3478)
    private val local = addressOf("10.0.0.1", 4000)

    private fun TestScope.serve(
        net: VirtualIceNetwork,
        answerAfterMillis: Long,
    ) = SlowTurnServer(turn, answerAfterMillis).also { net.serve(backgroundScope, it, BufferFactory.Default, turn) }

    private fun session(
        scope: CoroutineScope,
        net: VirtualIceNetwork,
        vararg hostPorts: Int,
    ): NativePeerConnection {
        val ports = hostPorts.iterator()
        return session(
            scope,
            net,
            IceGatheringPolicy {
                GatherPlan(listOf(addressOf("10.0.0.1", ports.next())), turnServers = listOf(TurnServer(turn, "alice", "secret")))
            },
        )
    }

    private suspend fun NativePeerConnection.offer() = setLocalDescription(SdpType.Offer, createOffer().orFail().sdp).orFail()

    private fun VirtualIceNetwork.endsOfAlice() = openEnds.filter { it.ip == local.ip }

    @Test
    fun closeReturnsAtOnceAndTheRelayGrantedLaterGoesBack() =
        sessionTest {
            val net = testNet()
            val server = serve(net, answerAfterMillis = 500)
            val pc = session(backgroundScope, net, 4000)
            pc.offer()
            delay(100)
            assertEquals(2, net.endsOfAlice().size)

            val at = currentTime
            pc.close()
            assertEquals(at, currentTime, "the application does not wait for the server")
            assertEquals(PeerConnectionState.Closed(Side.Here), pc.connectionState.value)
            assertTrue(local !in net.openEnds)

            delay(1_000)
            assertEquals(1, server.granted)
            assertEquals(0, server.live)
            assertEquals(emptyList(), net.endsOfAlice())
        }

    @Test
    fun aServerThatNeverAnswersKeepsAnEndForAShortWhileOnly() =
        sessionTest {
            val net = testNet()
            serve(net, answerAfterMillis = 3_600_000)
            val job = Job(coroutineContext.job)
            val pc = session(CoroutineScope(coroutineContext + job), net, 4000)
            pc.offer()
            delay(100)
            val at = currentTime
            job.cancelAndJoin()
            assertEquals(2_000, currentTime - at)
            assertEquals(emptyList(), net.endsOfAlice())
        }

    @Test
    fun aRelayAskedForByAGenerationThatIsRolledBackGoesBack() =
        sessionTest {
            val net = testNet()
            val server = serve(net, answerAfterMillis = 500)
            val bob = session(backgroundScope, net, hostAt("10.0.0.2", 5000))
            val alice = session(backgroundScope, net, 4000, 4001)
            backgroundScope.launch { alice.localIceCandidates.receiveAsFlow().collect { bob.addIceCandidate(it).orFail() } }
            backgroundScope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it).orFail() } }
            val offer = alice.createOffer().orFail().sdp
            alice.setLocalDescription(SdpType.Offer, offer).orFail()
            bob.setRemoteDescription(SdpType.Offer, offer).orFail()
            val answer = bob.createAnswer().orFail().sdp
            bob.setLocalDescription(SdpType.Answer, answer).orFail()
            alice.setRemoteDescription(SdpType.Answer, answer).orFail()
            delay(1_000)
            assertIs<PeerConnectionState.Connected>(alice.connectionState.value)
            assertEquals(1, server.live)

            alice.restartIce()
            alice.offer()
            delay(100)
            alice.rollback().orFail()
            delay(2_000)
            assertEquals(2, server.granted)
            assertEquals(1, server.live, "the first generation's relay stays, the abandoned one's is given back")
        }
}

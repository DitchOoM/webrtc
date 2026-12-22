package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.asLifetimeSeconds
import com.ditchoom.webrtc.stun.ofLifetime
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A relay the server grants after the session stopped wanting it goes back to the server. */
class RelayGivenBackTest {
    private val turn = addressOf("10.0.0.91", 3478)
    private val local = addressOf("10.0.0.1", 4000)

    private class Answer(
        val to: PeerKey,
        val dueNanos: Long,
        val bytes: ReadBuffer,
        val then: () -> Unit,
    )

    /** Answers an Allocate [answerAfterMillis] after its first request, and a Refresh at once. */
    private inner class SlowTurnServer(
        private val answerAfterMillis: Long,
    ) : DatagramMachine {
        private val answers = ArrayList<Answer>()
        private val asked = HashSet<PeerKey>()
        var granted = 0
        var returned = 0

        val live: Int get() = granted - returned

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) {
            val request = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
            val method = request.messageType.method
            val id = request.transactionId
            val reply = StunMessageBuilder.of(StunClass.SuccessResponse, method, id)
            if (method == StunMethod.Allocate && asked.add(from)) {
                val relayed = addressOf("10.0.0.91", 50_000 + asked.size)
                reply.add(RawAttribute.ofXorAddress(StunAttributeType.XorRelayedAddress, relayed, id))
                reply.add(RawAttribute.ofLifetime(600u))
                answers += Answer(from, now.raw + answerAfterMillis * 1_000_000, reply.encode()) { granted++ }
            } else if (method == StunMethod.Refresh) {
                val given = request.firstOrNull(StunAttributeType.Lifetime)?.asLifetimeSeconds() == 0u
                answers += Answer(from, now.raw, reply.encode()) { if (given) returned++ }
            }
            request.release()
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            var wake = DatagramWake.Idle
            for (answer in answers.toList()) {
                if (answer.dueNanos > now.raw) {
                    wake = wake.earlier(DatagramWake.at(Nanos(answer.dueNanos)))
                } else if (out.put(answer.to, turn.toPeerKey(), answer.bytes) == Put.Taken) {
                    answers -= answer
                    answer.then()
                    answer.bytes.freeIfNeeded()
                }
            }
            return wake
        }
    }

    private fun TestScope.serve(
        net: VirtualIceNetwork,
        answerAfterMillis: Long,
    ) = SlowTurnServer(answerAfterMillis).also { net.serve(backgroundScope, it, BufferFactory.Default, turn) }

    private fun session(
        scope: CoroutineScope,
        net: VirtualIceNetwork,
        vararg hostPorts: Int,
    ): NativePeerConnection {
        val ports = hostPorts.iterator()
        return NativePeerConnection(
            scope,
            net,
            IceGatheringPolicy {
                GatherPlan(listOf(addressOf("10.0.0.1", ports.next())), turnServers = listOf(TurnServer(turn, "alice", "secret")))
            },
        )
    }

    private suspend fun NativePeerConnection.offer() = setLocalDescription(SdpType.Offer, createOffer())

    private fun VirtualIceNetwork.endsOfAlice() = openEnds.filter { it.ip == local.ip }

    @Test
    fun closeReturnsAtOnceAndTheRelayGrantedLaterGoesBack() =
        runTest {
            val net = testNet()
            val server = serve(net, answerAfterMillis = 500)
            val pc = session(backgroundScope, net, 4000)
            pc.offer()
            delay(100)
            assertEquals(2, net.endsOfAlice().size)

            val at = currentTime
            pc.close()
            assertEquals(at, currentTime, "the application does not wait for the server")
            assertEquals(PeerConnectionState.Closed, pc.connectionState.value)
            assertTrue(local !in net.openEnds)

            delay(1_000)
            assertEquals(1, server.granted)
            assertEquals(0, server.live)
            assertEquals(emptyList(), net.endsOfAlice())
        }

    @Test
    fun aServerThatNeverAnswersKeepsAnEndForAShortWhileOnly() =
        runTest {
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
        runTest {
            val net = testNet()
            val server = serve(net, answerAfterMillis = 500)
            val bob = NativePeerConnection(backgroundScope, net, hostAt("10.0.0.2", 5000))
            val alice = session(backgroundScope, net, 4000, 4001)
            backgroundScope.launch { alice.localIceCandidates.collect { bob.addIceCandidate(it) } }
            backgroundScope.launch { bob.localIceCandidates.collect { alice.addIceCandidate(it) } }
            val offer = alice.createOffer()
            alice.setLocalDescription(SdpType.Offer, offer)
            bob.setRemoteDescription(SdpType.Offer, offer)
            val answer = bob.createAnswer()
            bob.setLocalDescription(SdpType.Answer, answer)
            alice.setRemoteDescription(SdpType.Answer, answer)
            delay(1_000)
            assertIs<PeerConnectionState.Connected>(alice.connectionState.value)
            assertEquals(1, server.live)

            alice.restartIce()
            alice.offer()
            delay(100)
            alice.setLocalDescription(SdpType.Rollback, "")
            delay(2_000)
            assertEquals(2, server.granted)
            assertEquals(1, server.live, "the first generation's relay stays, the abandoned one's is given back")
        }
}

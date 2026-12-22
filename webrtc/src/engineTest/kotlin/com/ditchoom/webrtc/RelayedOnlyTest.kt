package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.TappedIceNetwork
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.serveOn
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a session that offers only relayed candidates (`iceTransportPolicy` "relay") promises its peer, on the virtual net, with a
 * peer that writes down every datagram it receives and every candidate line it is given: the peer is never shown a local address,
 * and nothing but the relay's address ever arrives from the session.
 */
class RelayedOnlyTest {
    private val factory = BufferFactory.Default
    private val local = addressOf("10.0.0.1", 4000)
    private val stun = addressOf("10.0.0.90", 3478)
    private val turn = addressOf("10.0.0.91", 3478)
    private val relayEnds = listOf(addressOf("10.0.0.91", 50_000), addressOf("10.0.0.91", 50_001))

    private fun relayedOnly(withTurn: Boolean = true) =
        IceGatheringPolicy {
            GatherPlan(
                hosts = listOf(local),
                stunServers = listOf(stun),
                turnServers = if (withTurn) listOf(TurnServer(turn, "alice", "secret")) else emptyList(),
                offer = CandidateOffer.RelayedOnly,
            )
        }

    private class Scene(
        val net: VirtualIceNetwork,
        val stunServer: StunServerMachine,
    )

    private fun TestScope.scene(): Scene {
        val net = testNet()
        val stunServer = StunServerMachine()
        net.serve(backgroundScope, stunServer, factory, stun)
        val server = TurnServerMachine(turn.toPeerKey(), relayEnds.map { it.toPeerKey() }, factory, mapOf("alice" to "secret"))
        net.serve(backgroundScope, server, factory, turn, *relayEnds.toTypedArray())
        return Scene(net, stunServer)
    }

    @Test
    fun theSessionOpensNoHostEndAsksNoStunServerAndShowsItsPeerOnlyTheRelay() =
        runTest {
            val scene = scene()
            val net = scene.net
            val bobNet = TappedIceNetwork(net)
            val alice = NativePeerConnection(backgroundScope, net, relayedOnly())
            val bob = NativePeerConnection(backgroundScope, bobNet, hostAt("10.0.0.2", 5000))

            // Signalling, with a peer that keeps every line it is given.
            val given = ArrayList<String>()
            backgroundScope.launch {
                alice.candidateLines.collect {
                    given += it
                    bob.addIceCandidate(it)
                }
            }
            backgroundScope.launch { bob.localIceCandidates.receiveAsFlow().collect { alice.addIceCandidate(it) } }
            val offer = alice.createOffer().sdp
            alice.setLocalDescription(SdpType.Offer, offer)
            bob.setRemoteDescription(SdpType.Offer, offer)
            val answer = bob.createAnswer().sdp
            bob.setLocalDescription(SdpType.Answer, answer)
            alice.setRemoteDescription(SdpType.Answer, answer)
            withTimeout(60_000) { alice.connectionState.first { it is PeerConnectionState.Connected } }
            withTimeout(60_000) { bob.connectionState.first { it is PeerConnectionState.Connected } }

            // 1. No host end: the only end of the session's address is the relay's own, on a port the system chose.
            val ends = net.everOpened.filter { it.ip == local.ip }
            assertEquals(1, ends.size, "the relay's end and no other: $ends")
            assertFalse(local in net.everOpened, "the planned host end was never opened")
            // 2. No Binding request reached the server named in the plan.
            assertEquals(0, scene.stunServer.served)
            // 3. Every line is a relayed one with its related address written as zeros, and no local address is in them or the offer.
            assertTrue(given.isNotEmpty(), "a relayed candidate was signalled")
            for (line in given) {
                assertTrue(" typ relay " in line, line)
                assertTrue(" raddr 0.0.0.0 rport 0" in line, line)
                assertFalse("10.0.0.1 " in line, line)
            }
            assertFalse(Regex("10\\.0\\.0\\.1(?![0-9])").containsMatchIn(offer), "the offer names no local address")
            // 5. The peer is shown the relayed address as the source of every datagram, and no other.
            assertTrue(bobNet.sources.isNotEmpty())
            assertTrue(bobNet.sources.all { it in relayEnds }, "sources seen by the peer: ${bobNet.sources.toSet()}")
        }

    @Test
    fun theRelaysOwnEndTakesDatagramsFromItsServerOnlyAndAnswersNobodyElse() =
        runTest {
            val scene = scene()
            val net = scene.net
            val alice = NativePeerConnection(backgroundScope, net, relayedOnly())
            alice.setLocalDescription(SdpType.Offer, alice.createOffer().sdp)
            alice.candidateLines.first()
            val relayEnd = net.everOpened.single { it.ip == local.ip }

            val prober = PayloadPeer(addressOf("10.0.0.77", 6000).toPeerKey(), relayEnd.toPeerKey())
            val loop = net.serveOn(backgroundScope, prober, factory, addressOf("10.0.0.77", 6000))
            val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, TransactionId.fresh(), factory).encode()
            val bytes = request.readByteArray(request.remaining()).copyOf() // used once, copied for js where the array is the lent memory
            loop.post(LoopCommand { _, _ -> prober.send(bytes) })
            delay(5_000)

            assertTrue(prober.received.isEmpty(), "a STUN request sent straight to the relay's end gets no answer")
            assertTrue(alice.connectionState.value !is PeerConnectionState.Failed)
        }

    @Test
    fun withNoTurnServerThereIsNoCandidateNoEndAndTheSessionFailsWithNoLocalCandidates() =
        runTest {
            val scene = scene()
            val alice = NativePeerConnection(backgroundScope, scene.net, relayedOnly(withTurn = false))
            val lines = ArrayList<String>()
            backgroundScope.launch { alice.candidateLines.collect { lines += it } }
            alice.setLocalDescription(SdpType.Offer, alice.createOffer().sdp)
            val state = withTimeout(120_000) { alice.connectionState.first { it is PeerConnectionState.Failed } }
            assertEquals(PeerConnectionState.Failed(PeerConnectionFailureReason.Ice(IceFailureReason.NoLocalCandidates)), state)
            assertTrue(lines.isEmpty(), "no candidate: $lines")
            assertTrue(scene.net.everOpened.none { it.ip == local.ip }, "no end: ${scene.net.everOpened}")
            assertEquals(0, scene.stunServer.served)
        }
}

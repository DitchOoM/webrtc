package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SctpClosedException
import com.ditchoom.webrtc.sctp.datachannel.send
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** How a session ends, and that no data channel exists before its peer has proved who it is. */
class SessionEndAndIdentityTest {
    private class Pair(
        val alice: NativePeerConnection,
        val bob: NativePeerConnection,
    )

    private fun TestScope.pair(
        net: com.ditchoom.datagramsim.VirtualIceNetwork,
        aliceScope: CoroutineScope = backgroundScope,
    ): Pair {
        val alice = NativePeerConnection(aliceScope, net, hostAt("10.0.0.1", 4000))
        val bob = NativePeerConnection(backgroundScope, net, hostAt("10.0.0.2", 5000))
        backgroundScope.launch { alice.localIceCandidates.collect { bob.addIceCandidate(it) } }
        backgroundScope.launch { bob.localIceCandidates.collect { alice.addIceCandidate(it) } }
        return Pair(alice, bob)
    }

    private suspend fun Pair.negotiate(offerAsBobSeesIt: (String) -> String = { it }) {
        val offer = alice.createOffer().sdp
        alice.setLocalDescription(SdpType.Offer, offer)
        bob.setRemoteDescription(SdpType.Offer, offerAsBobSeesIt(offer))
        val answer = bob.createAnswer().sdp
        bob.setLocalDescription(SdpType.Answer, answer)
        alice.setRemoteDescription(SdpType.Answer, answer)
    }

    private suspend fun connected(pc: NativePeerConnection) = pc.connectionState.first { it is PeerConnectionState.Connected }

    @Test
    fun aCancelledScopeEndsTheSessionAsCloseDoesAndThePeerIsTold() =
        runTest {
            val net = testNet()
            val job = Job(coroutineContext.job)
            val p = pair(net, CoroutineScope(coroutineContext + job))
            p.negotiate()
            connected(p.alice)
            connected(p.bob)

            val at = currentTime
            job.cancelAndJoin()

            assertEquals(PeerConnectionState.Closed, p.alice.connectionState.value)
            assertTrue(net.openEnds.none { it == addressOf("10.0.0.1", 4000) }, "her end is closed: ${net.openEnds}")
            p.bob.connectionState.first { it == PeerConnectionState.Closed }
            assertEquals(at, currentTime, "bob heard the shutdown, he did not wait for consent to expire")
            p.alice.close() // still allowed, and does nothing
        }

    @Test
    fun aPeerThatIsGoneCostsACloseNoMoreThanItsBudget() =
        runTest {
            val net = testNet()
            val p = pair(net)
            p.negotiate()
            connected(p.alice)
            connected(p.bob)
            net.takeDown(addressOf("10.0.0.2", 5000))
            val at = currentTime
            p.alice.close()
            assertEquals(PeerConnectionConfig.Default.gracefulShutdownTimeout.inWholeMilliseconds, currentTime - at)
            assertEquals(PeerConnectionState.Closed, p.alice.connectionState.value)
        }

    @Test
    fun aPeerWithAnotherCertificateGetsNoDataChannelAndTheSessionSaysWhy() =
        runTest {
            val p = pair(testNet())
            val chat = p.alice.createDataChannel(DataChannelConfig(label = "chat"))
            val sent = async { assertFailsWith<SctpClosedException> { chat.send(DataChannelPayload.Text("secret")) } }
            val offered = async { p.bob.incomingDataChannels.toList() }
            val other = List(32) { "5A" }.joinToString(":")
            p.negotiate { offer ->
                offer.lines().joinToString("\r\n") { if (it.startsWith("a=fingerprint:")) "a=fingerprint:sha-256 $other" else it }
            }

            val failed = p.bob.connectionState.first { it is PeerConnectionState.Failed }
            assertEquals(PeerConnectionState.Failed(PeerConnectionFailureReason.Dtls(DtlsFailureReason.FingerprintMismatch)), failed)
            delay(60_000)
            assertEquals(failed, p.bob.connectionState.value, "nothing brings it back")
            p.bob.close()
            p.alice.close()
            assertEquals(emptyList(), offered.await(), "bob was never offered a channel")
            sent.await()
        }

    @Test
    fun aDescriptionWithoutAFingerprintIsRefusedBeforeAnyHandshake() =
        runTest {
            val p = pair(testNet())
            p.negotiate { offer -> offer.lines().filterNot { it.startsWith("a=fingerprint:") }.joinToString("\r\n") }
            assertEquals(
                PeerConnectionState.Failed(PeerConnectionFailureReason.Dtls(DtlsFailureReason.FingerprintMissing)),
                p.bob.connectionState.first { it is PeerConnectionState.Failed },
            )
        }
}

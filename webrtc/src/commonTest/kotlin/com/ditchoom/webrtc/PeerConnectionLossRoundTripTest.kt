@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.SignatureSupport
import com.ditchoom.buffer.crypto.signatures
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * A whole establishment (ICE, DTLS, SCTP, a data channel) survives the loss of any one datagram, wherever it falls. The loss is
 * placed, not drawn: which datagram is lost is the scenario, so a run does not depend on what the sessions' own random ids are.
 */
class PeerConnectionLossRoundTripTest {
    // More than an establishment that loses datagrams needs; virtual, so it costs nothing.
    private val timeout = 180.seconds

    @Test
    fun losingAnyOneOfTheFirstDatagramsOfEitherPeerStillEstablishes() {
        if (!engineCryptoAvailable()) return // the browsers' own stack does this there
        for (port in listOf(ALICE_PORT, BOB_PORT)) {
            for (lost in 0 until PLACES) establishes("$port loses datagram $lost") { from, index -> from == port && index == lost }
        }
    }

    /**
     * Three losses for each peer, fewer than the tries every layer has within its own limit. A pattern without an end would also count
     * the consent checks, whose times are drawn, and could fall on the same retransmission again and again.
     */
    @Test
    fun losingEveryFourthOfTheFirstDatagramsOfBothPeersStillEstablishes() {
        if (!engineCryptoAvailable()) return
        for (phase in 0 until 4) establishes("every fourth, from $phase") { _, index -> index < PLACES && index % 4 == phase }
    }

    /**
     * Bob is connected and alice waits for his COOKIE ACK, which is lost each time: the answers to her COOKIE ECHO at 4.5 s, 10.5 s and
     * 22.5 s, then the COOKIE ECHO of 46.5 s itself (RFC 9260 section 5.1, the timer doubles from 3 s). The next one gets through.
     */
    @Test
    fun theLastWordOfTheAssociationsHandshakeLostFourTimesStillEstablishes() {
        if (!engineCryptoAvailable()) return
        establishes("COOKIE ACK lost") { from, index ->
            when (currentTime) {
                in 0L until 4_500L -> index % 4 == 3
                4_500L, 10_500L, 22_500L -> from == BOB_PORT
                46_500L -> from == ALICE_PORT
                else -> false
            }
        }
    }

    /** [loses] is asked with the sender's port and how many datagrams that sender sent before. */
    private fun establishes(
        what: String,
        loses: TestScope.(from: Int, index: Int) -> Boolean,
    ) = runTest {
        val net = testNet()
        val sent = HashMap<Int, Int>()
        net.net.dropRule =
            VirtualDatagramNet.DropRule { from, _, _ ->
                val index = sent[from.port] ?: 0
                sent[from.port] = index + 1
                loses(from.port, index)
            }
        val alice = NativePeerConnection(backgroundScope, net, hostAt("10.0.0.1", ALICE_PORT))
        val bob = NativePeerConnection(backgroundScope, net, hostAt("10.0.0.2", BOB_PORT))
        trickle(backgroundScope, from = alice, to = bob)
        trickle(backgroundScope, from = bob, to = alice)
        alice.createDataChannel(DataChannelConfig(label = "chat"))

        val offer = alice.createOffer()
        alice.setLocalDescription(SdpType.Offer, offer)
        bob.setRemoteDescription(SdpType.Offer, offer)
        val answer = bob.createAnswer()
        bob.setLocalDescription(SdpType.Answer, answer)
        alice.setRemoteDescription(SdpType.Answer, answer)

        assertNotNull(withTimeoutOrNull(timeout) { alice.awaitConnected() }, "alice reached Connected ($what)")
        assertNotNull(withTimeoutOrNull(timeout) { bob.awaitConnected() }, "bob reached Connected ($what)")
        assertNotNull(withTimeoutOrNull(timeout) { bob.incomingDataChannels.first() }, "bob received the data channel ($what)")
    }

    private fun trickle(
        scope: CoroutineScope,
        from: NativePeerConnection,
        to: NativePeerConnection,
    ) {
        scope.launch {
            from.localIceCandidates.collect { to.addIceCandidate(it) }
        }
    }

    private suspend fun NativePeerConnection.awaitConnected(): PeerConnectionState =
        connectionState.first {
            when (it) {
                is PeerConnectionState.Connected -> true
                is PeerConnectionState.Failed -> error("expected a connection, but PeerConnection failed: ${it.reason}")
                else -> false
            }
        }

    private fun engineCryptoAvailable(): Boolean = CryptoCapabilities.signatures(SignatureScheme.EcdsaP256) is SignatureSupport.Blocking

    private companion object {
        const val ALICE_PORT = 4000
        const val BOB_PORT = 5000

        /**
         * Every datagram up to the first exchange on the data channel, and some after it. Not more: from then on the consent checks go
         * out at times of their own random choice (RFC 7675 section 5.1), and which datagram is the next fourth one is chance.
         */
        const val PLACES = 24
    }
}

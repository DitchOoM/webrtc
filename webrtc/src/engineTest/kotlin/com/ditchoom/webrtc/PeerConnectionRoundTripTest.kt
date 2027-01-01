@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The W6 exit fixture: a **full PeerConnection API round-trip** with scripted signaling, over the vnet,
 * under `sessionTest` virtual time. Two [NativePeerConnection]s negotiate offer/answer, trickle candidates,
 * establish ICE + (plaintext) DTLS + SCTP, and exchange data-channel messages both ways — exercising the
 * whole consumer API (ARCHITECTURE §3.1) end to end. The real-DTLS end-to-end is the exit gate once W4 lands.
 */
class PeerConnectionRoundTripTest {
    private val timeout = 60.seconds
    private val epoch = Instant.fromEpochSeconds(0)

    @Test
    fun full_offer_answer_data_channel_round_trip() =
        sessionTest {
            val net = testNet()

            val alice =
                session(
                    scope = backgroundScope,
                    network = net,
                    gathering = hostAt("10.0.0.1", 4000),
                )
            val bob =
                session(
                    scope = backgroundScope,
                    network = net,
                    gathering = hostAt("10.0.0.2", 5000),
                )

            // Trickle: pipe each peer's local candidates into the other (the app's signaling channel).
            trickle(backgroundScope, from = alice, to = bob)
            trickle(backgroundScope, from = bob, to = alice)

            // The offerer creates a data channel before negotiating (the common browser pattern).
            val channel = alice.createDataChannel(DataChannelConfig(label = "chat")).orFail()

            // Scripted offer/answer over the app's signaling seam.
            val offer = alice.createOffer().orFail().sdp
            alice.setLocalDescription(SdpType.Offer, offer).orFail()
            bob.setRemoteDescription(SdpType.Offer, offer).orFail()
            val answer = bob.createAnswer().orFail().sdp
            bob.setLocalDescription(SdpType.Answer, answer).orFail()
            alice.setRemoteDescription(SdpType.Answer, answer).orFail()

            assertNotNull(withTimeoutOrNull(timeout) { alice.awaitConnected() }, "alice connected")
            assertNotNull(withTimeoutOrNull(timeout) { bob.awaitConnected() }, "bob connected")

            // Bob receives the data channel the offerer opened.
            val incoming = withTimeoutOrNull(timeout) { bob.incomingDataChannels.receive() }
            assertNotNull(incoming, "bob received the data channel")

            channel.send(textBuffer("ping")).orFail()
            channel.send(textBuffer("from-alice")).orFail()
            val received =
                withTimeoutOrNull(timeout) { List(2) { incoming.nextText() } }
            assertEquals(listOf("ping", "from-alice"), received)

            incoming.send(textBuffer("pong")).orFail()
            assertEquals("pong", withTimeoutOrNull(timeout) { channel.nextText() })

            assertTrue(alice.negotiation.value.state is com.ditchoom.webrtc.sdp.SignalingState.Stable)
        }

    /**
     * The deterministic sibling of the L2 harness's `s7/close-one` phase (`Semantics.kt`): ONE data
     * channel is closed mid-session while the association keeps running — RFC 8831 §6.7's close, which is
     * an RFC 6525 stream reset, not a shutdown. `DataChannelCloseTest` proves the same three properties on
     * a bare [com.ditchoom.webrtc.sctp.datachannel.SctpDataChannelStack] pair; this one proves them
     * through the WHOLE stack (ICE + DTLS seam + SCTP + DCEP + the PeerConnection API) over the vnet, with
     * the far side running exactly the dumb universal reflector every interop answerer runs.
     */
    @Test
    fun closing_one_channel_keeps_its_neighbour_and_recycles_the_stream_id() =
        sessionTest {
            val (alice, bob) = connectedPeers()

            // The far side is the harness reflector, not a cooperating test peer: for every channel it is
            // offered, echo every message back on that channel. It has no idea a close is coming.
            backgroundScope.launch {
                bob.incomingDataChannels.receiveAsFlow().collect { channel ->
                    launch { channel.echoAll() }
                }
            }

            val victim = alice.createDataChannel(DataChannelConfig(label = "s7/victim")).orFail()
            val keep = alice.createDataChannel(DataChannelConfig(label = "s7/keep")).orFail()
            val victimId = victim.openId()
            assertEquals("v0", echo(victim, "v0"), "the victim channel is live before the close")
            assertEquals("k0", echo(keep, "k0"), "its neighbour is live before the close")

            victim.close()

            // (1) The reset took exactly one stream: the neighbour still round-trips.
            assertEquals("k1", echo(keep, "k1"), "the neighbour survived its sibling's close")

            // (2) The peer closed its half too — the only offerer-side evidence of that is the id coming
            // back, since our stack recycles one only after BOTH directions have been reset.
            val reopened = alice.createDataChannel(DataChannelConfig(label = "s7/reopen")).orFail()
            assertEquals(victimId, reopened.openId(), "the closed stream id was handed back, so the peer reset its half")

            // (3) …and the recycled id works on the wire: the peer accepted a fresh DCEP OPEN on it and
            // delivered its first ordered message rather than dropping SSN 0 as a duplicate of the old one.
            assertEquals("r0", echo(reopened, "r0"), "the recycled stream carries traffic again")
        }

    /** Send [text] and return what came back on the same channel — the harness's `echoesBack`, asserted. */
    private suspend fun echo(
        channel: DataChannel,
        text: String,
    ): String? {
        channel.send(textBuffer(text)).orFail()
        return withTimeoutOrNull(timeout) { channel.nextText() }
    }

    /** Two peers, negotiated over scripted signaling and both [PeerConnectionState.Connected], on the vnet. */
    private suspend fun TestScope.connectedPeers(): Pair<NativePeerConnection, NativePeerConnection> {
        val net = testNet()
        val alice =
            session(
                scope = backgroundScope,
                network = net,
                gathering = hostAt("10.0.0.1", 4000),
            )
        val bob =
            session(
                scope = backgroundScope,
                network = net,
                gathering = hostAt("10.0.0.2", 5000),
            )
        trickle(backgroundScope, from = alice, to = bob)
        trickle(backgroundScope, from = bob, to = alice)

        val offer = alice.createOffer().orFail().sdp
        alice.setLocalDescription(SdpType.Offer, offer).orFail()
        bob.setRemoteDescription(SdpType.Offer, offer).orFail()
        val answer = bob.createAnswer().orFail().sdp
        bob.setLocalDescription(SdpType.Answer, answer).orFail()
        alice.setRemoteDescription(SdpType.Answer, answer).orFail()

        assertNotNull(withTimeoutOrNull(timeout) { alice.awaitConnected() }, "alice connected")
        assertNotNull(withTimeoutOrNull(timeout) { bob.awaitConnected() }, "bob connected")
        return alice to bob
    }

    private fun trickle(
        scope: CoroutineScope,
        from: NativePeerConnection,
        to: NativePeerConnection,
    ) {
        scope.launch {
            from.localIceCandidates.receiveAsFlow().collect { to.addIceCandidate(it).orFail() }
        }
    }

    private suspend fun NativePeerConnection.awaitConnected(): PeerConnectionState =
        connectionState.first {
            when (it) {
                is PeerConnectionState.Connected -> true
                is PeerConnectionState.Failed -> error("expected a connection, but PeerConnection failed: ${it.why}")
                else -> false
            }
        }

    private fun textBuffer(s: String): ReadBuffer {
        val bytes = s.encodeToByteArray()
        val buf = BufferFactory.managed().allocate(maxOf(1, bytes.size).bytes, ByteOrder.BIG_ENDIAN)
        for (b in bytes) buf.writeByte(b)
        buf.resetForRead()
        buf.setLimit(bytes.size)
        return buf
    }

    private fun ReadBuffer.text(): String {
        val out = StringBuilder()
        for (i in position() until limit()) out.append((get(i).toInt() and 0xFF).toChar())
        return out.toString()
    }
}

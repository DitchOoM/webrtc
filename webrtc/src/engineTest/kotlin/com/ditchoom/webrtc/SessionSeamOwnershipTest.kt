@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * **Every seam of a session returns its memory, not just the receive side.**
 *
 * `PooledReceiveChunkTest` covers the datagrams a session *receives*. This one puts a separate tracker on
 * each factory a session is built from, so the **send** seams are held to the same standard:
 *
 * - `IceConfig.bufferFactory` — every STUN request, response, consent check and TURN message.
 * - `SctpConfig.bufferFactory` — every encoded SCTP packet, reassembly copy and DCEP message.
 *
 * One tracker per seam, never one shared: a single factory across two seams produces a number that
 * cannot be attributed to either, which is the mistake that made an earlier relay fixture report "2 of 4
 * leaked" where two were harness scenery.
 *
 * Each peer gets its own trackers too. Alice and Bob are separate endpoints with separate lifetimes, and
 * a shared tracker would let one peer's discipline mask the other's leak.
 */
class SessionSeamOwnershipTest {
    private val timeout = 60.seconds
    private val epoch = Instant.fromEpochSeconds(0)

    @Test
    fun a_session_returns_every_buffer_from_every_seam() =
        sessionTest {
            val aliceIce = LeakTrackingFactory()
            val aliceSctp = LeakTrackingFactory()
            val bobIce = LeakTrackingFactory()
            val bobSctp = LeakTrackingFactory()
            val aliceDtls = LeakTrackingFactory()
            val bobDtls = LeakTrackingFactory()

            val net = testNet()

            val alice =
                session(
                    scope = backgroundScope,
                    network = net,
                    gathering = hostAt("10.0.0.1", 4000),
                    dtls = PureKotlinDtls(DtlsConfig(bufferFactory = aliceDtls)),
                    config =
                        PeerConnectionConfig.Default
                            .withIce(
                                IceConfig(bufferFactory = aliceIce),
                            ).withSctp(SctpConfig(bufferFactory = aliceSctp)),
                )
            val bob =
                session(
                    scope = backgroundScope,
                    network = net,
                    gathering = hostAt("10.0.0.2", 5000),
                    dtls = PureKotlinDtls(DtlsConfig(bufferFactory = bobDtls)),
                    config =
                        PeerConnectionConfig.Default
                            .withIce(
                                IceConfig(bufferFactory = bobIce),
                            ).withSctp(SctpConfig(bufferFactory = bobSctp)),
                )

            trickle(backgroundScope, from = alice, to = bob)
            trickle(backgroundScope, from = bob, to = alice)

            val channel = alice.createDataChannel(DataChannelConfig(label = "seams")).orFail()
            val offer = alice.createOffer().orFail().sdp
            alice.setLocalDescription(SdpType.Offer, offer).orFail()
            bob.setRemoteDescription(SdpType.Offer, offer).orFail()
            val answer = bob.createAnswer().orFail().sdp
            bob.setLocalDescription(SdpType.Answer, answer).orFail()
            alice.setRemoteDescription(SdpType.Answer, answer).orFail()

            assertNotNull(withTimeoutOrNull(timeout) { alice.awaitConnected() }, "alice connected")
            assertNotNull(withTimeoutOrNull(timeout) { bob.awaitConnected() }, "bob connected")

            val incoming = withTimeoutOrNull(timeout) { bob.incomingDataChannels.receive() }
            assertNotNull(incoming, "bob received the data channel")
            channel.send(textBuffer("ping")).orFail()
            assertEquals("ping", withTimeoutOrNull(timeout) { incoming.nextText() })
            incoming.send(textBuffer("pong")).orFail()
            assertEquals("pong", withTimeoutOrNull(timeout) { channel.nextText() })

            alice.close()
            bob.close()
            // The SCTP seam releases from the data-channel stack's writer coroutine, deliberately — that
            // is the ordering that keeps a reclaim behind the sends it must not overtake. So the drain
            // finishes just after `close()` returns, and an assertion that ran ahead of it would be
            // measuring a half-finished teardown rather than the code.
            testScheduler.advanceUntilIdle()

            // `assertNoLeaks` first: it names WHICH buffer was never freed, which the chunk count cannot.
            // If it passes and the chunk probe fails, the cause is an unreleased slice instead.
            aliceIce.assertNoLeaks("alice's ICE seam")
            aliceIce.assertPoolDrained("alice's ICE seam")
            bobIce.assertPoolDrained("bob's ICE seam")
            for (records in listOf(aliceDtls, bobDtls)) {
                records.assertNoLeaks("the DTLS seam")
                records.assertPoolDrained("the DTLS seam")
            }
            // The SCTP seam is a gate now too. It used to record **15 of 15** chunks still referenced here
            // and assert only that the gap was open, because `SctpOutput.Transmit` could not say which of
            // two owners a packet belonged to — a control packet is the driver's, a DATA packet is the
            // retransmission queue's, and no release at the emit site could be right for both. Splitting
            // the type (`Transmit.Owned` / `Transmit.Retained` + `ReclaimRetained`) is what made this
            // assertable; `SctpSendSeamOwnershipTest` measures the same seam with nothing else under it.
            aliceSctp.assertNoLeaks("alice's SCTP seam")
            aliceSctp.assertPoolDrained("alice's SCTP seam")
            bobSctp.assertNoLeaks("bob's SCTP seam")
            bobSctp.assertPoolDrained("bob's SCTP seam")
        }

    private fun trickle(
        scope: CoroutineScope,
        from: NativePeerConnection,
        to: NativePeerConnection,
    ) {
        scope.launch { from.localIceCandidates.receiveAsFlow().collect { to.addIceCandidate(it).orFail() } }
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
}

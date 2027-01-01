package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.NetworkRefusal
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Two sessions over this platform's own UDP sockets, on loopback. Everything above the sockets is proven on the virtual network; what
 * is proven here is what only a kernel has: ports, waiting, and a port that somebody else holds.
 *
 * Both sessions share one thread, so a loop that blocked it would stop the other. The watchdog only ends a test that hangs.
 */
class RealUdpLoopbackTest {
    private val factory = SharedMemory()

    private fun session(
        scope: CoroutineScope,
        at: TransportAddress = addressOf("127.0.0.1", 0),
    ) = NativePeerConnection(
        scope = scope,
        network = network,
        gathering = IceGatheringPolicy { GatherPlan(listOf(at)) },
        dtls = PureKotlinDtls(DtlsConfig(bufferFactory = factory)),
        config =
            PeerConnectionConfig.Default.withIce(IceConfig(bufferFactory = factory)).withSctp(SctpConfig(bufferFactory = factory)),
    )

    private val network = UdpIceNetwork(BufferFactory.deterministic())

    @AfterTest
    fun endTheNetworksThreads() = network.close()

    private fun check(test: suspend (CoroutineScope) -> Unit) =
        runBlocking {
            withTimeout(WATCHDOG) {
                val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
                test(scope)
                factory.assertAllBack()
                scope.coroutineContext.job.cancelAndJoin()
            }
        }

    @Test
    fun a_data_channel_over_real_sockets_echoes_and_closes() =
        check { scope ->
            val offerer = session(scope)
            val answerer = session(scope)
            scope.launch { offerer.localIceCandidates.receiveAsFlow().collect { answerer.addIceCandidate(it).orFail() } }
            scope.launch { answerer.localIceCandidates.receiveAsFlow().collect { offerer.addIceCandidate(it).orFail() } }

            val channel = offerer.createDataChannel(DataChannelConfig(label = "loopback")).orFail()
            val offer = offerer.createOffer().orFail().sdp
            offerer.setLocalDescription(SdpType.Offer, offer).orFail()
            answerer.setRemoteDescription(SdpType.Offer, offer).orFail()
            val answer = answerer.createAnswer().orFail().sdp
            answerer.setLocalDescription(SdpType.Answer, answer).orFail()
            offerer.setRemoteDescription(SdpType.Answer, answer).orFail()

            for (pc in listOf(offerer, answerer)) {
                val settled = pc.connectionState.first { it is PeerConnectionState.Connected || it is PeerConnectionState.Failed }
                assertIs<PeerConnectionState.Connected>(settled, "$settled")
            }
            val incoming = answerer.incomingDataChannels.receive()
            channel.send("ping").orFail()
            assertEquals("ping", incoming.nextText())
            incoming.send("pong").orFail()
            assertEquals("pong", channel.nextText())

            offerer.close()
            assertEquals(PeerConnectionState.Closed(Side.Peer), answerer.connectionState.first { it is PeerConnectionState.Closed })
            answerer.close()
        }

    /** A port somebody else holds: the session says so and fails for that. It does not stay in Connecting. */
    @Test
    fun a_taken_port_is_a_notice_with_its_reason_and_the_session_ends() =
        check { scope ->
            val holder = network.enter()
            val held = assertIs<com.ditchoom.webrtc.ice.EndOpened.Opened>(holder.open(addressOf("127.0.0.1", 0), EndFragmentation.Allowed))
            val pc = session(scope, held.local)
            pc.setLocalDescription(SdpType.Offer, pc.createOffer().orFail().sdp).orFail()

            val missing =
                pc.diagnostics
                    .filterIsInstance<SessionDiagnostic.CandidateUnavailable>()
                    .first()
            val notice = assertIs<IceGatheringNotice.AddressUnusable>(missing.notice)
            assertEquals(held.local, notice.address)
            assertEquals(NetworkRefusal.AddressInUse, notice.why)
            assertEquals(
                PeerConnectionState.Lost(PeerConnectionFailureReason.Ice(IceFailureReason.NoLocalCandidates)),
                pc.connectionState.first { it is PeerConnectionState.Lost },
            )

            pc.close()
            held.link.close()
            holder.close()
        }

    private companion object {
        val WATCHDOG = 60.seconds
    }
}

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Much data over this platform's own UDP sockets, in the default memory and with collections in between, arrives as it was sent.
 *
 * The watchdog only ends a test that hangs.
 */
class RealUdpTransferTest {
    @Test
    fun a_large_transfer_arrives_as_it_was_sent() = transfer(messageBytes = 64 * 1024, messages = 256)

    @Test
    fun many_small_messages_arrive_as_they_were_sent() = transfer(messageBytes = 100, messages = 20_000)

    private fun transfer(
        messageBytes: Int,
        messages: Int,
    ) = runBlocking(Dispatchers.Default) {
        withTimeout(WATCHDOG) {
            val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
            val sender = session(scope)
            val receiver = session(scope)
            scope.launch { sender.localIceCandidates.receiveAsFlow().collect { receiver.addIceCandidate(it).orFail() } }
            scope.launch { receiver.localIceCandidates.receiveAsFlow().collect { sender.addIceCandidate(it).orFail() } }
            val file = sender.createDataChannel(DataChannelConfig(label = "file")).orFail()
            val offer = sender.createOffer().orFail().sdp
            sender.setLocalDescription(SdpType.Offer, offer).orFail()
            receiver.setRemoteDescription(SdpType.Offer, offer).orFail()
            val answer = receiver.createAnswer().orFail().sdp
            receiver.setLocalDescription(SdpType.Answer, answer).orFail()
            sender.setRemoteDescription(SdpType.Answer, answer).orFail()

            val incoming = receiver.incomingDataChannels.receive()
            val received =
                scope.async {
                    var count = 0
                    var wrong = 0
                    val end =
                        incoming.receiveEach { message ->
                            val bytes = (message as ReceivedMessage.Binary).bytes
                            assertEquals(messageBytes, bytes.remaining)
                            while (bytes.remaining > 0) if (bytes.readByte() != count.toByte()) wrong++
                            count++
                            if (count % (messages / COLLECTIONS) == 0) System.gc()
                        }
                    Triple(count, wrong, end)
                }
            repeat(messages) { file.send(message(messageBytes, it.toByte())).orFail() }
            file.close()
            assertEquals(Triple(messages, 0, ChannelEnd.Closed(Side.Peer)), received.await())

            sender.close()
            receiver.close()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private val network = UdpIceNetwork()

    @AfterTest
    fun endTheNetworksThreads() = network.close()

    private fun session(scope: CoroutineScope) =
        NativePeerConnection(
            scope = scope,
            network = network,
            gathering = IceGatheringPolicy { GatherPlan(listOf(addressOf("127.0.0.1", 0))) },
            dtls = PureKotlinDtls(),
        )

    private fun message(
        size: Int,
        value: Byte,
    ): PlatformBuffer {
        val buffer = BufferFactory.Default.allocate(size.bytes, ByteOrder.BIG_ENDIAN)
        repeat(size) { buffer.writeByte(value) }
        buffer.resetForRead()
        return buffer
    }

    private companion object {
        const val COLLECTIONS = 16
        val WATCHDOG = 120.seconds
    }
}

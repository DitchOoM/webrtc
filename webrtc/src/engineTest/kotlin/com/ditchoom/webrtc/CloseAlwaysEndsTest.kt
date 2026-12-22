package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SendFailedException
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `close()` ends the connection, whoever calls it and whatever goes wrong in it. */
class CloseAlwaysEndsTest {
    /** The usual `finally { pc.close() }`, at a moment when another call is still at work. */
    @Test
    fun aCancelledCallerClosesItToo() =
        runTest {
            val net = testNet()
            val pc = NativePeerConnection(backgroundScope, net, hostAt(ALICE, 4000))
            val user =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        pc.close()
                    }
                }
            val offer = pc.createOffer().sdp
            val busy = launch(start = CoroutineStart.UNDISPATCHED) { pc.setLocalDescription(SdpType.Offer, offer) }
            assertTrue(busy.isActive, "it waits for its loop, and holds the negotiation meanwhile")
            user.cancel()
            user.join()
            assertEquals(PeerConnectionState.Closed, pc.connectionState.value)
            assertEquals(SignalingState.Closed, pc.signalingState.value)
            assertTrue(net.openEnds.isEmpty())
        }

    @Test
    fun aStepThatThrowsDoesNotSkipTheOnesAfterIt() =
        runTest {
            val memory = RefusesToTakeBack()
            val pc =
                NativePeerConnection(
                    backgroundScope,
                    testNet(),
                    hostAt(ALICE, 4000),
                    PureKotlinDtls(DtlsConfig(bufferFactory = memory)),
                )
            pc.createOffer().sdp
            val channel = pc.createDataChannel(DataChannelConfig(label = "waits"))
            val sent = async { assertFailsWith<SendFailedException> { channel.send(DataChannelPayload.Text("waits")) } }
            val offered = async { pc.incomingDataChannels.toList() }
            testScheduler.runCurrent()
            memory.refuses = true
            pc.close()
            testScheduler.runCurrent()
            assertTrue(memory.asked > 0, "the certificate's memory was to be given back")
            assertEquals(PeerConnectionState.Closed, pc.connectionState.value)
            assertEquals(SignalingState.Closed, pc.signalingState.value)
            assertTrue(sent.isCompleted && offered.isCompleted, "and whoever waited is told")
        }

    /** Memory that cannot be given back once [refuses] is set. */
    private class RefusesToTakeBack : BufferFactory by BufferFactory.Default {
        var refuses = false
        var asked = 0

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = Kept(BufferFactory.Default.allocate(size, byteOrder))

        private inner class Kept(
            private val real: PlatformBuffer,
        ) : PlatformBuffer by real,
            BufferWrapper {
            override fun wrapped(): PlatformBuffer = real

            override fun freeNativeMemory() {
                if (refuses) {
                    asked++
                    error("it cannot be given back")
                }
                real.freeNativeMemory()
            }
        }
    }
}

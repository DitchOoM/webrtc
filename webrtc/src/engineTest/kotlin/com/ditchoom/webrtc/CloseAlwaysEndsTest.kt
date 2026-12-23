package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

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
            assertEquals(PeerConnectionState.Closed(Side.Here), pc.connectionState.value)
            assertEquals(SignalingState.Closed, pc.negotiation.value.state)
            assertTrue(net.openEnds.isEmpty())
        }

    /** What a caller does after the close, it does also when it has been cancelled: another thing to close is the usual one. */
    @Test
    fun aCancelledCallerGoesOnAfterTheClose() =
        runTest {
            val net = testNet()
            // Its own dispatcher, as that of real sockets: the caller comes back from another one.
            val elsewhere =
                object : IceNetwork by net {
                    override val setup: CoroutineContext = StandardTestDispatcher(testScheduler)
                }
            val pc = NativePeerConnection(backgroundScope, elsewhere, hostAt(ALICE, 4000))
            pc.createOffer()
            var closedTheNext = false
            val user =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        pc.close()
                        closedTheNext = true
                    }
                }
            user.cancel()
            user.join()
            assertEquals(PeerConnectionState.Closed(Side.Here), pc.connectionState.value)
            assertTrue(closedTheNext)
        }

    /** The peer does not answer, so the close takes its whole time. Who began it leaves, and who closes as well waits for the same end. */
    @Test
    fun aCallerThatLeavesWhileItWaitsLeavesNothingOpenAndTheSecondOneWaits() =
        runTest {
            val net = testNet()
            val peers = TwoPeers(backgroundScope, net)
            peers.connect()
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
            val began = currentTime
            val first = launch { peers.alice.close() }
            testScheduler.advanceTimeBy(500)
            assertTrue(first.isActive, "it waits for the peer")
            first.cancel()
            var secondTook = -1L
            launch {
                peers.alice.close()
                secondTook = currentTime - began
                assertEquals(PeerConnectionState.Closed(Side.Here), peers.alice.connectionState.value)
                assertEquals(emptyList(), peers.endsOf(ALICE))
            }.join()
            assertEquals(PeerConnectionConfig.Default.gracefulShutdownTimeout.inWholeMilliseconds, secondTook)
        }

    /** Nothing of the data channels' own goodbye arrives. The one of DTLS (RFC 8446 section 6.1), sent when the time for that is over, does. */
    @Test
    fun aPeerThatMissedTheShutdownIsToldByDtls() =
        runTest {
            for (closes in listOf("alice", "bob")) {
                val net = testNet()
                val peers = TwoPeers(backgroundScope, net)
                peers.connect()
                val (one, other) = if (closes == "alice") peers.alice to peers.bob else peers.bob to peers.alice
                net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
                val began = currentTime
                val closing = launch { one.close() }
                testScheduler.advanceTimeBy(PeerConnectionConfig.Default.gracefulShutdownTimeout - 1.milliseconds)
                assertTrue(closing.isActive)
                net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
                other.connectionState.first { it !is PeerConnectionState.Connected }
                assertEquals(PeerConnectionState.Closed(Side.Peer), other.connectionState.value, "$closes closed")
                assertEquals(PeerConnectionConfig.Default.gracefulShutdownTimeout.inWholeMilliseconds, currentTime - began)
            }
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
            val sent = async { kindOf { channel.send("waits") } }
            val offered = async { pc.incomingDataChannels.toList() }
            testScheduler.runCurrent()
            memory.refuses = true
            pc.close()
            testScheduler.runCurrent()
            assertTrue(memory.asked > 0, "the certificate's memory was to be given back")
            assertEquals(PeerConnectionState.Closed(Side.Here), pc.connectionState.value)
            assertEquals(SignalingState.Closed, pc.negotiation.value.state)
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

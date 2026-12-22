package com.ditchoom.webrtc

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SctpRole
import com.ditchoom.webrtc.sctp.datachannel.SendFailedException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A channel that waits for the peer is opened or told that it never will be, wherever it is when the session ends. */
class WaitingChannelsTest {
    private fun machine() =
        DataChannelMachine(
            PeerKey.v4(9, 0xC0000201L),
            PeerKey.v4(9, 0xC0000202L),
            { SctpPathShape(PathAddressFamily.Ipv4, PathOverheadBytes(28)) },
            SctpRole.Client,
            NoArrivals,
            SctpConfig(),
            errorDetection = TransportErrorDetection.CrcOnly,
        )

    /** It is in nobody's hands for a moment: the one that waited for it has been given it, and is cancelled before it runs. */
    @Test
    fun oneThatIsHandedOverWhenTheSessionEndsIsTold() =
        runTest {
            val waiting = WaitingChannels()
            val binding = launch { waiting.bindTo(machine()) }
            testScheduler.runCurrent()
            val channel = waiting.add(DataChannelConfig(label = "handed over"))
            val sent = async { assertFailsWith<SendFailedException> { channel.send(DataChannelPayload.Text("waits")) } }
            binding.cancel()
            waiting.end(CLOSED)
            testScheduler.runCurrent()
            assertTrue(sent.isCompleted)
        }

    @Test
    fun oneThatIsStillInTheQueueIsToldAndNoMoreAreTaken() =
        runTest {
            val waiting = WaitingChannels()
            val channel = waiting.add(DataChannelConfig(label = "waits"))
            waiting.end(CLOSED)
            val failure = assertFailsWith<SendFailedException> { channel.send(DataChannelPayload.Text("waits")) }
            assertSame(CLOSED, failure.cause)
            assertSame(CLOSED, assertFailsWith<PeerConnectionClosedException> { waiting.add(DataChannelConfig(label = "late")) })
        }

    private companion object {
        val CLOSED = PeerConnectionClosedException(ConnectionEnd.Closed)
    }
}

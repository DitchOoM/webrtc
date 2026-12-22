package com.ditchoom.webrtc

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SctpRole
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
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

    private fun channel(label: String) = SessionChannel(DataChannelConfig(label = label), MutableStateFlow(PeerConnectionState.New))

    /** It is in nobody's hands for a moment: the one that waited for it has been given it, and is cancelled before it runs. */
    @Test
    fun oneThatIsHandedOverWhenTheSessionEndsIsTold() =
        runTest {
            val waiting = WaitingChannels()
            val binding = launch { waiting.bindTo(ChannelsOnWire(machine()) { END }) }
            testScheduler.runCurrent()
            val channel = channel("handed over").also(waiting::add)
            val sent = async { kindOf { channel.send(DataChannelPayload.Text("waits")) } }
            binding.cancel()
            waiting.end(END)
            testScheduler.runCurrent()
            assertTrue(sent.isCompleted)
        }

    @Test
    fun oneThatIsStillInTheQueueIsToldAndNoMoreAreTaken() =
        runTest {
            val waiting = WaitingChannels()
            val channel = channel("waits").also(waiting::add)
            waiting.end(END)
            assertEquals(END.kind(), kindOf { channel.send("waits") })
            val late = channel("late").also(waiting::add)
            assertEquals(DataChannelState.Closed(DataChannelEnd.ConnectionOver(END)), late.state.value)
        }

    private companion object {
        val END = ConnectionEnd.Failed(PeerConnectionFailureReason.Dtls(DtlsFailureReason.HandshakeTimeout))
    }
}

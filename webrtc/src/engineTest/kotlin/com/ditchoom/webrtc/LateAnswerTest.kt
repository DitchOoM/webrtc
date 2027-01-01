package com.ditchoom.webrtc

import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The signalling takes its time with the answer. The one who answered has a pair at once, because its checks are answered without a description, and its
 * handshake begins on it; nobody can answer that before the description has arrived. ICE waits 39.5 seconds for it (RFC 8863), so the handshake does too.
 */
class LateAnswerTest {
    @Test
    fun anAnswerThatArrivesWhileIceStillLooksConnectsThem() {
        for (takes in listOf(29.seconds, 31.seconds, 35.seconds, 39.seconds)) connectsAfter(takes)
    }

    private fun connectsAfter(takes: Duration) =
        sessionTest {
            val peers = TwoPeers(backgroundScope, testNet())
            val channel = peers.alice.createDataChannel(DataChannelConfig(label = "chat")).orFail()
            peers.alice.offerTo(peers.bob)
            val answer =
                peers.bob
                    .createAnswer()
                    .orFail()
                    .sdp
            peers.bob.setLocalDescription(SdpType.Answer, answer).orFail()
            delay(takes)
            peers.alice.setRemoteDescription(SdpType.Answer, answer).orFail()
            val arrived = currentTime
            peers.alice.connectionState.first { it is PeerConnectionState.Connected || it is PeerConnectionState.Failed }
            peers.bob.connectionState.first { it is PeerConnectionState.Connected || it is PeerConnectionState.Failed }
            assertTrue(
                peers.bob.connectionState.value is PeerConnectionState.Connected,
                "$takes: ${peers.bob.connectionState.value}, and here ${peers.alice.connectionState.value}",
            )
            channel.state.first { it is DataChannelState.Open }
            // Its flight goes out each four seconds at most, and once more when a datagram overtook the first check.
            assertTrue(currentTime - arrived <= 5_000, "$takes: ${currentTime - arrived} ms after the answer")
            assertEquals("late", TwoPeers.echo(channel, "late"))
        }
}

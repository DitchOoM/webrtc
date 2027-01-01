@file:OptIn(ExperimentalWasmJsInterop::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.promise
import kotlinx.coroutines.withTimeout
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The wasmJs mirror of the js browser-delegation Karma test: two real in-browser `RTCPeerConnection`s
 * driven through our wasmJs [PeerConnection] delegation (offer/answer, trickle, a data-channel
 * message) over a localhost loopback — proving [webRtc] maps our
 * API onto the browser's own `RTCPeerConnection` through the `@JsFun`/`JsString` wasm-interop bridge
 * (ARCHITECTURE §1.1). This is the runtime validation of the W6 wasmJs follow-up.
 *
 * Outside a browser (`RTCPeerConnection` absent) the loopback body no-ops so the suite stays green on
 * `wasmJsNodeTest`, but only after asserting what the platform reports (webrtc#126).
 */
@OptIn(DelicateCoroutinesApi::class)
class PeerConnectionDelegationTest {
    @Test
    fun delegates_to_rtc_peer_connection_over_a_loopback(): Promise<JsAny?> =
        GlobalScope.promise {
            val scope = CoroutineScope(Dispatchers.Default)
            val support = webRtc(scope)
            if (support !is WebRtcSupport.Available) {
                // Node: nothing to delegate to, and no raw-UDP actual to fall back on either.
                assertEquals(
                    WebRtcSupport.Unavailable(WebRtcUnavailable.NoDatagramTransport),
                    support,
                    "wasmJs outside a browser must report the missing datagram transport at config time",
                )
                return@promise null
            }

            val alice = support.webRtc.peerConnection().orFail()
            val bob = support.webRtc.peerConnection().orFail()

            trickle(scope, from = alice, to = bob)
            trickle(scope, from = bob, to = alice)

            val channel = alice.createDataChannel(DataChannelConfig(label = "chat")).orFail()

            val offer = alice.createOffer().orFail().sdp
            alice.setLocalDescription(SdpType.Offer, offer).orFail()
            bob.setRemoteDescription(SdpType.Offer, offer).orFail()
            val answer = bob.createAnswer().orFail().sdp
            bob.setLocalDescription(SdpType.Answer, answer).orFail()
            alice.setRemoteDescription(SdpType.Answer, answer).orFail()

            withTimeout(20.seconds) {
                val incoming = bob.incomingDataChannels.receive()
                channel.send(textBuffer("hi-over-rtcpeerconnection")).orFail()
                assertEquals("hi-over-rtcpeerconnection", incoming.nextText())
            }

            alice.close()
            bob.close()
            null
        }

    private fun trickle(
        scope: CoroutineScope,
        from: PeerConnection,
        to: PeerConnection,
    ) {
        scope.launch {
            from.localIceCandidates.receiveAsFlow().collect { to.addIceCandidate(it).orFail() }
        }
    }

    private fun textBuffer(s: String): ReadBuffer {
        val text = s.encodeToByteArray()
        val buf = BufferFactory.Default.allocate(maxOf(1, text.size).bytes, ByteOrder.BIG_ENDIAN)
        for (b in text) buf.writeByte(b)
        buf.resetForRead()
        buf.setLimit(text.size)
        return buf
    }

    private fun ReadBuffer.text(): String {
        val out = StringBuilder()
        for (i in position() until limit()) out.append((get(i).toInt() and 0xFF).toChar())
        return out.toString()
    }
}

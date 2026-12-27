package com.ditchoom.webrtc.samples

import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.Description
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.WebRtcErrorKind
import com.ditchoom.webrtc.WebRtcException
import com.ditchoom.webrtc.send
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A server that answers any number of clients. One [WebRtc] serves them all, and closing it ends them all. */
class EchoServer(
    private val webRtc: WebRtc,
) {
    /** Serves one client until it is gone. Its trouble is its own: nothing of it reaches the other clients. */
    suspend fun serve(signaling: Signaling) {
        val pc = webRtc.peerConnection()
        try {
            coroutineScope {
                val signals = launch { signaling.receiveEach { hear(pc, signaling, it) } }
                launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }
                for (channel in pc.incomingDataChannels) launch { echo(channel) }
                signals.cancel() // the connection is over
            }
        } finally {
            pc.close()
        }
    }

    private suspend fun hear(
        pc: PeerConnection,
        signaling: Signaling,
        signal: Signal,
    ) {
        try {
            when (signal) {
                is Signal.Trickle -> pc.addIceCandidate(signal.candidate)
                is Signal.Describe -> {
                    pc.setRemoteDescription(signal.description)
                    if (signal.description is Description.Offer) signaling.send(pc.setLocalDescription())
                }
            }
        } catch (e: WebRtcException) {
            println("a client's signal was not used: ${e.kind}") // a client may send anything
        }
    }
}

/** Sends every message back, until the channel or its connection ends. */
internal suspend fun echo(channel: DataChannel) {
    try {
        val end =
            channel.receiveEach { message ->
                when (message) {
                    is ReceivedMessage.Text -> channel.send("echo: ${message.text}")
                    is ReceivedMessage.Binary -> channel.send(message.bytes)
                }
            }
        println("${channel.config.label}: $end")
    } catch (e: WebRtcException) {
        if (e.kind is WebRtcErrorKind.UsedWrongly) throw e
        println("${channel.config.label}: gone in the middle of an answer")
    }
}

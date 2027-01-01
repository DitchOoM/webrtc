package com.ditchoom.webrtc.samples

import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.Description
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.send
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A server that answers any number of clients. One [WebRtc] serves them all, and closing it ends them all. */
class EchoServer(
    private val webRtc: WebRtc,
) {
    /** Serves one client until it is gone. Its trouble is its own: nothing of it reaches the other clients. */
    suspend fun serve(signaling: Signaling) {
        val pc = webRtc.peerConnection().getOrElse { return }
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
        // A client may send anything: what is not used is said, and the next signal is heard.
        when (signal) {
            is Signal.Trickle -> unlessOver { pc.addIceCandidate(signal.candidate) }
            is Signal.Describe ->
                unlessOver {
                    pc.setRemoteDescription(signal.description).fold(
                        { if (signal.description is Description.Offer) signaling.sendMade(pc.setLocalDescription()) else Outcome.Ok },
                        { Outcome.failed(it) },
                    )
                }
            is Signal.Unreadable -> println("a client's signal was not used: ${signal.why}")
        }
    }
}

/** Sends every message back, until the channel or its connection ends. */
internal suspend fun echo(channel: DataChannel) {
    val end =
        channel.receiveEach { message ->
            when (message) {
                is ReceivedMessage.Text -> channel.send("echo: ${message.text}")
                is ReceivedMessage.Binary -> channel.send(message.bytes)
            }.fold({ }, { why -> println("${channel.config.label}: gone in the middle of an answer: $why") })
        }
    println("${channel.config.label}: $end")
}

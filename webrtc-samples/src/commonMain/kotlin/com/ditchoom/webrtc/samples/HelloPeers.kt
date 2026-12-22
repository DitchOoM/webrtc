package com.ditchoom.webrtc.samples

import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.RtcPeerConnection
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.createDataChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Two peers in one process exchange a text message: what alice hears. */
suspend fun helloPeers(
    scope: CoroutineScope,
    webRtc: WebRtc,
    heard: (String) -> Unit,
) {
    val alice = webRtc.peerConnection()
    val bob = webRtc.peerConnection()
    scope.launch { for (candidate in alice.localIceCandidates) bob.addIceCandidate(candidate) }
    scope.launch { for (candidate in bob.localIceCandidates) alice.addIceCandidate(candidate) }

    val chat = alice.createDataChannel("chat")
    bob.setRemoteDescription(alice.setLocalDescription())
    alice.setRemoteDescription(bob.setLocalDescription())
    scope.launch { answerOneQuestion(bob) }

    chat.send("hello")
    chat.receiveEach { message -> if (message is ReceivedMessage.Text) heard(message.text) }.let { heard("$it") }
    alice.close()
    bob.close()
}

private suspend fun answerOneQuestion(bob: RtcPeerConnection) {
    val channel = bob.incomingDataChannels.receive()
    val end =
        channel.receiveEach { question ->
            if (question is ReceivedMessage.Text) channel.send("${question.text}, too")
            channel.close()
        }
    println("bob's channel: $end")
}

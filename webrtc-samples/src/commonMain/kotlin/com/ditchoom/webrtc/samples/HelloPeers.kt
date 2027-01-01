package com.ditchoom.webrtc.samples

import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.receiveOne
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Two peers in one process exchange a text message: what alice hears. */
suspend fun helloPeers(
    scope: CoroutineScope,
    webRtc: WebRtc,
    heard: (String) -> Unit,
) {
    val alice = webRtc.peerConnection().getOrElse { return }
    val bob = webRtc.peerConnection().getOrElse { return }
    scope.launch { for (candidate in alice.localIceCandidates) unlessOver { bob.addIceCandidate(candidate) } }
    scope.launch { for (candidate in bob.localIceCandidates) unlessOver { alice.addIceCandidate(candidate) } }

    val chat = alice.createDataChannel("chat").getOrElse { return }
    bob.setRemoteDescription(alice.setLocalDescription().getOrElse { return }).getOrElse { return }
    alice.setRemoteDescription(bob.setLocalDescription().getOrElse { return }).getOrElse { return }
    scope.launch { answerOneQuestion(bob) }

    chat.send("hello").getOrElse { return }
    heard("${chat.receiveOne { (it as? ReceivedMessage.Text)?.text }}")
    alice.close()
    bob.close()
}

private suspend fun answerOneQuestion(bob: PeerConnection) {
    val channel = bob.incomingDataChannels.receive()
    channel.receiveOne { question -> if (question is ReceivedMessage.Text) channel.send("${question.text}, too").getOrElse { } }
}

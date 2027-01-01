package com.ditchoom.webrtc.samples

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Lent
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.ChannelEnd
import com.ditchoom.webrtc.ChannelNotCreated
import com.ditchoom.webrtc.ConnectionEnd
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.GatheredDescription
import com.ditchoom.webrtc.HostNames
import com.ditchoom.webrtc.IceRestartPolicy
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.PeerConnectionState
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.WebRtcFailure
import com.ditchoom.webrtc.WebRtcSupport
import com.ditchoom.webrtc.awaitConnected
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.IceServerCredentials
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.association.PathMtuPolicy
import com.ditchoom.webrtc.sctp.association.Reliability
import com.ditchoom.webrtc.webRtc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

// The blocks of the README, each in a function that compiles.

fun start(scope: CoroutineScope): WebRtc? {
    val webRtc =
        when (val support = webRtc(scope) { iceServers = listOf(IceServer("stun:stun.example.org")) }) {
            is WebRtcSupport.Available -> support.webRtc
            is WebRtcSupport.Unavailable -> return null.also { println("no WebRTC here: ${support.why}") }
        }
    return webRtc
}

suspend fun call(
    scope: CoroutineScope,
    webRtc: WebRtc,
    signaling: Signaling,
) {
    val pc = webRtc.peerConnection().getOrElse { return }
    val chat = pc.createDataChannel("chat").getOrElse { return }

    scope.launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }
    signaling.sendMade(pc.setLocalDescription())

    scope.launch {
        signaling.receiveEach { signal ->
            when (signal) {
                is Signal.Describe -> unlessOver { pc.setRemoteDescription(signal.description) }
                is Signal.Trickle -> unlessOver { pc.addIceCandidate(signal.candidate) }
                is Signal.Unreadable -> println("not used: ${signal.why}")
            }
        }
    }

    chat.send("hello").getOrElse { } // waits until the peer is there
}

suspend fun answer(
    webRtc: WebRtc,
    signaling: Signaling,
    offer: Signal.Describe,
): Outcome<PeerConnection, WebRtcFailure> {
    val pc = webRtc.peerConnection().getOrElse { return Outcome.failed(it) }
    pc.setRemoteDescription(offer.description).getOrElse { return Outcome.failed(it) }
    signaling.sendMade(pc.setLocalDescription()).getOrElse { return Outcome.failed(it) }
    return Outcome.ok(pc)
}

suspend fun messages(
    pc: PeerConnection,
    chat: DataChannel,
    picture: ReadBuffer,
    show: (String) -> Unit,
    store: (Lent) -> Unit,
) {
    chat.send("hello").getOrElse { return } // a text, a String in a browser
    chat.send(picture).getOrElse { return } // bytes, an ArrayBuffer in a browser; the memory stays yours

    val end =
        chat.receiveEach { message ->
            when (message) {
                is ReceivedMessage.Text -> show(message.text)
                is ReceivedMessage.Binary -> store(message.bytes) // lent until the block ends; copy() keeps it
            }
        }
    when (end) {
        is ChannelEnd.Closed -> show("closed by ${end.by}") // and everything the peer had sent before has arrived
        is ChannelEnd.ConnectionEnded -> show("connection closed by ${end.by}")
        is ChannelEnd.Failed -> show("lost: ${end.why}")
        is ChannelEnd.Refused -> show("never opened: ${end.why}")
    }

    for (channel in pc.incomingDataChannels) show("the peer opened ${channel.config.label}")
}

suspend fun channels(pc: PeerConnection): Outcome<DataChannel, ChannelNotCreated> {
    val positions =
        pc.createDataChannel("positions") {
            delivery = DeliveryOrder.Unordered
            reliability = Reliability.MaxRetransmits(0)
        }
    return positions
}

suspend fun errors(
    pc: PeerConnection,
    show: (String) -> Unit,
) {
    pc.awaitConnected().fold(
        { },
        { over ->
            when (val end = over.end) {
                is ConnectionEnd.Failed -> show("no way to the peer: ${end.why}") // and its kind says whose matter it is
                is ConnectionEnd.Closed -> Unit
            }
        },
    )
}

suspend fun lostPath(
    pc: PeerConnection,
    show: (String) -> Unit,
) {
    pc.connectionState.collect { state ->
        when (state) {
            is PeerConnectionState.NotAnswering -> show("no answer for ${state.since.elapsedNow()}") // it often comes back by itself
            is PeerConnectionState.Lost -> pc.restartIce() // it may come back; negotiationNeeded asks for the offer
            is PeerConnectionState.Failed -> show("over: ${state.why}")
            else -> Unit
        }
    }
}

fun settings(scope: CoroutineScope): WebRtcSupport =
    webRtc(scope) {
        iceServers =
            listOf(
                IceServer("stun:stun.example.org"),
                IceServer("turn:turn.example.org", IceServerCredentials.LongTerm("user", "secret")),
            )
        lostPathPatience = 30.seconds // a server whose clients come and go; two minutes unless you say so
        ownStack {
            hostNames = HostNames.Published // names in place of this host's addresses, as a browser tells them
            gracefulShutdownTimeout = 1.seconds
            sctp { pathMtu = PathMtuPolicy.Discover() }
            iceRestart = IceRestartPolicy.OnLostPath // when a path is lost, and not already when the network changes
        }
    }

suspend fun withoutTrickle(
    pc: PeerConnection,
    post: suspend (com.ditchoom.webrtc.Description) -> com.ditchoom.webrtc.Description,
) {
    when (val offer = pc.setLocalDescriptionWithCandidates().getOrElse { return }) {
        is GatheredDescription.Complete -> pc.setRemoteDescription(post(offer.description)).getOrElse { }
        // a server was slow; it may still do
        is GatheredDescription.Partial -> pc.setRemoteDescription(post(offer.description)).getOrElse { }
    }
}

fun isUp(pc: PeerConnection): Boolean = pc.connectionState.value is PeerConnectionState.Connected

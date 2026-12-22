package com.ditchoom.webrtc.samples

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.Lent
import com.ditchoom.webrtc.ChannelEnd
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.GatheredDescription
import com.ditchoom.webrtc.HostNames
import com.ditchoom.webrtc.IceRestartPolicy
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.PeerConnectionState
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.WebRtcErrorKind
import com.ditchoom.webrtc.WebRtcException
import com.ditchoom.webrtc.WebRtcSupport
import com.ditchoom.webrtc.awaitConnected
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.IceServerCredentials
import com.ditchoom.webrtc.ice.NetworkMonitorSupport
import com.ditchoom.webrtc.ice.systemNetworkMonitor
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.association.PathMtuPolicy
import com.ditchoom.webrtc.sctp.association.SctpReliability
import com.ditchoom.webrtc.webRtc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes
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
    val pc = webRtc.peerConnection()
    val chat = pc.createDataChannel("chat")

    scope.launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }
    signaling.send(pc.setLocalDescription())

    scope.launch {
        signaling.receiveEach { signal ->
            when (signal) {
                is Signal.Describe -> pc.setRemoteDescription(signal.description)
                is Signal.Trickle -> pc.addIceCandidate(signal.candidate)
            }
        }
    }

    chat.send("hello") // waits until the peer is there
}

suspend fun answer(
    webRtc: WebRtc,
    signaling: Signaling,
    offer: Signal.Describe,
): PeerConnection {
    val pc = webRtc.peerConnection()
    pc.setRemoteDescription(offer.description)
    signaling.send(pc.setLocalDescription())
    return pc
}

suspend fun messages(
    pc: PeerConnection,
    chat: DataChannel,
    picture: ReadBuffer,
    show: (String) -> Unit,
    store: (Lent) -> Unit,
) {
    chat.send("hello") // a text, a String in a browser
    chat.send(picture) // bytes, an ArrayBuffer in a browser; the memory stays yours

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

suspend fun channels(pc: PeerConnection): DataChannel {
    val positions =
        pc.createDataChannel("positions") {
            delivery = DeliveryOrder.Unordered
            reliability = SctpReliability.MaxRetransmits(0)
        }
    return positions
}

suspend fun errors(
    pc: PeerConnection,
    show: (String) -> Unit,
) {
    try {
        pc.awaitConnected()
    } catch (e: WebRtcException) {
        when (val kind = e.kind) {
            is WebRtcErrorKind.UsedWrongly -> throw e // a mistake in this program
            is WebRtcErrorKind.Network -> show("no way to the peer: ${kind.why}")
            is WebRtcErrorKind.Peer -> show("$kind") // the other side, or what the signalling brought of it
            is WebRtcErrorKind.Closed -> Unit
            is WebRtcErrorKind.Internal -> throw e
        }
    }
}

suspend fun lostPath(
    pc: PeerConnection,
    show: (String) -> Unit,
) {
    pc.connectionState.collect { state ->
        when (state) {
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
        lostPathPatience = 2.minutes // a phone in a tunnel; 30 seconds unless you say so
        ownStack {
            hostNames = HostNames.Published // names in place of this host's addresses, as a browser tells them
            gracefulShutdownTimeout = 1.seconds
            sctp { pathMtu = PathMtuPolicy.Discover() }
            when (val support = systemNetworkMonitor()) {
                is NetworkMonitorSupport.Available -> iceRestart = IceRestartPolicy.OnNetworkChange(support.monitor)
                is NetworkMonitorSupport.Unavailable -> println("a move to another network goes unnoticed: ${support.reason}")
            }
        }
    }

suspend fun withoutTrickle(
    pc: PeerConnection,
    post: suspend (com.ditchoom.webrtc.Description) -> com.ditchoom.webrtc.Description,
) {
    when (val offer = pc.setLocalDescriptionWithCandidates()) {
        is GatheredDescription.Complete -> pc.setRemoteDescription(post(offer.description))
        is GatheredDescription.Partial -> pc.setRemoteDescription(post(offer.description)) // a server was slow; it may still do
    }
}

fun isUp(pc: PeerConnection): Boolean = pc.connectionState.value is PeerConnectionState.Connected

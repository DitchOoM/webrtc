package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.sctp.datachannel.Connection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.SctpClosedException
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal const val ALICE = "10.0.0.1"
internal const val BOB = "10.0.0.2"

/** Two sessions on one virtual net whose candidates reach each other; bob sends back whatever he gets. */
internal class TwoPeers(
    private val scope: CoroutineScope,
    val net: VirtualIceNetwork,
    val alice: NativePeerConnection,
    val bob: NativePeerConnection,
) {
    /** Every candidate line alice has told. */
    val toldByAlice = ArrayList<String>()

    constructor(
        scope: CoroutineScope,
        net: VirtualIceNetwork,
        alicesPlans: IceGatheringPolicy = GenerationalGathering(ALICE, 4000),
        bobsPlans: IceGatheringPolicy = GenerationalGathering(BOB, 5000),
    ) : this(scope, net, NativePeerConnection(scope, net, alicesPlans), NativePeerConnection(scope, net, bobsPlans))

    /** Takes the channels bob is offered, until there will be no more. */
    val accepting = scope.launch { bob.incomingDataChannels.receiveAsFlow().collect { c -> scope.launch { echoOn(c) } } }

    init {
        scope.launch {
            for (candidate in alice.localIceCandidates) {
                if (candidate is IceTrickle.Candidate) toldByAlice += candidate.line
                bob.hear(candidate)
            }
        }
        scope.launch { for (candidate in bob.localIceCandidates) alice.hear(candidate) }
    }

    /** One that comes after the connection it is for is closed is late, as on any signalling channel. */
    private suspend fun NativePeerConnection.hear(candidate: IceTrickle) {
        try {
            addIceCandidate(candidate)
        } catch (_: PeerConnectionClosedException) {
        }
    }

    /** Until the channel is over, which may be between a message and its echo. */
    private suspend fun echoOn(channel: Connection<DataChannelPayload>) {
        try {
            channel.receive().collect { channel.send(it) }
        } catch (_: SctpClosedException) {
        }
    }

    suspend fun negotiate(
        from: NativePeerConnection = alice,
        to: NativePeerConnection = bob,
    ) {
        from.offerTo(to)
        to.answerTo(from)
    }

    suspend fun connect(): Connection<DataChannelPayload> {
        val channel = alice.createDataChannel(DataChannelConfig(label = "chat"))
        negotiate()
        connected(alice)
        connected(bob)
        return channel
    }

    fun endsOf(ip: String): List<Int> =
        net.openEnds
            .filter { it.ip == addressOf(ip, 1).ip }
            .map { it.port.toInt() }
            .sorted()

    companion object {
        /** Virtual, so its length costs nothing. */
        const val LONG = 120_000L

        suspend fun connected(pc: NativePeerConnection): PeerConnectionState.Connected =
            withTimeout(LONG) { pc.connectionState.first { it is PeerConnectionState.Connected } as PeerConnectionState.Connected }

        suspend fun failed(pc: NativePeerConnection): PeerConnectionFailureReason =
            withTimeout(LONG) { (pc.connectionState.first { it is PeerConnectionState.Failed } as PeerConnectionState.Failed).reason }

        suspend fun echo(
            channel: Connection<DataChannelPayload>,
            text: String,
        ): String =
            withTimeout(LONG) {
                channel.send(DataChannelPayload.Text(text))
                channel.receive().first().contentAsString()
            }
    }
}

/** Makes an offer, applies it here and at [to]. */
internal suspend fun NativePeerConnection.offerTo(to: NativePeerConnection): String {
    val offer = createOffer().sdp
    setLocalDescription(SdpType.Offer, offer)
    to.setRemoteDescription(SdpType.Offer, offer)
    return offer
}

/** Makes an answer, applies it here and at [to]. */
internal suspend fun NativePeerConnection.answerTo(to: NativePeerConnection): String {
    val answer = createAnswer().sdp
    setLocalDescription(SdpType.Answer, answer)
    to.setRemoteDescription(SdpType.Answer, answer)
    return answer
}

internal fun ufragOf(sdp: String): String = valueOf(sdp, "a=ice-ufrag:")

internal fun valueOf(
    sdp: String,
    prefix: String,
): String =
    sdp
        .lineSequence()
        .first { it.startsWith(prefix) }
        .removePrefix(prefix)
        .trim()

internal fun CoroutineScope.launchCollect(
    from: NativePeerConnection,
    into: MutableList<String>,
) = launch { from.candidateLines.collect { into += it } }

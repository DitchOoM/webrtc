package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertNull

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

    /** How often alice has told that there are no more. */
    var endsToldByAlice = 0
        private set

    constructor(
        scope: CoroutineScope,
        net: VirtualIceNetwork,
        alicesPlans: IceGatheringPolicy = GenerationalGathering(ALICE, 4000),
        bobsPlans: IceGatheringPolicy = GenerationalGathering(BOB, 5000),
    ) : this(scope, net, session(scope, net, alicesPlans), session(scope, net, bobsPlans))

    /** Takes the channels bob is offered, until there will be no more. */
    val accepting = scope.launch { bob.incomingDataChannels.receiveAsFlow().collect { c -> scope.launch { echoOn(c) } } }

    init {
        scope.launch {
            bob.hearAll(alice.localIceCandidates) {
                when (it) {
                    is IceTrickle.Candidate -> toldByAlice += it.line
                    is IceTrickle.EndOfCandidates -> endsToldByAlice++
                }
                true
            }
        }
        scope.launch { alice.hearAll(bob.localIceCandidates) }
    }

    /** Until the channel is over, which may be between a message and its echo. */
    private suspend fun echoOn(channel: DataChannel) {
        try {
            channel.echoAll()
        } catch (over: WebRtcException) {
            check(over.kind !is WebRtcErrorKind.UsedWrongly) { "${over.kind}" }
        }
    }

    suspend fun negotiate(
        from: NativePeerConnection = alice,
        to: NativePeerConnection = bob,
    ) {
        from.offerTo(to)
        to.answerTo(from)
    }

    /** Until data channels are up as well. */
    suspend fun connect(): DataChannel {
        val channel = alice.createDataChannel(DataChannelConfig(label = "chat"))
        negotiate()
        connected(alice)
        connected(bob)
        withTimeout(LONG) { channel.state.first { it is DataChannelState.Open } }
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
            withTimeout(LONG * 2) { (pc.connectionState.first { it is PeerConnectionState.Failed } as PeerConnectionState.Failed).why }

        suspend fun lost(pc: NativePeerConnection): PeerConnectionFailureReason.NoPath =
            withTimeout(LONG) { (pc.connectionState.first { it is PeerConnectionState.Lost } as PeerConnectionState.Lost).why }

        suspend fun echo(
            channel: DataChannel,
            text: String,
        ): String =
            withTimeout(LONG) {
                channel.send(text)
                channel.nextText()
            }
    }
}

/** This, after [SdpGrammar] has had nothing against it. */
internal fun Description.inTheGrammar(): Description =
    also {
        if (it.sdp.isNotEmpty()) assertEquals(emptyList(), SdpGrammar.faultsOf(it.sdp), it.sdp)
    }

internal fun IceTrickle.inTheGrammar(): IceTrickle =
    also { if (it is IceTrickle.Candidate) assertNull(SdpGrammar.candidateFault(it.line), it.line) }

/** Hears the [candidates] of the other side that arrive. One that comes after this connection is over is late, as on any signalling channel. */
internal suspend fun PeerConnection.hearAll(
    candidates: ReceiveChannel<IceTrickle>,
    arrives: (IceTrickle) -> Boolean = { true },
) {
    for (candidate in candidates) {
        candidate.inTheGrammar()
        if (!arrives(candidate)) continue
        try {
            addIceCandidate(candidate)
        } catch (over: WebRtcException) {
            check(over.kind !is WebRtcErrorKind.UsedWrongly) { "${over.kind}" }
        }
    }
}

/** The id it has once it is open. */
internal suspend fun DataChannel.openId(): StreamId = (state.first { it is DataChannelState.Open } as DataChannelState.Open).id

/** Makes an offer, applies it here and at [to]. */
internal suspend fun NativePeerConnection.offerTo(to: NativePeerConnection): String {
    val offer = createOffer().inTheGrammar().sdp
    setLocalDescription(SdpType.Offer, offer)
    to.setRemoteDescription(SdpType.Offer, offer)
    return offer
}

/** Makes an answer, applies it here and at [to]. */
internal suspend fun NativePeerConnection.answerTo(to: NativePeerConnection): String {
    val answer = createAnswer().inTheGrammar().sdp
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

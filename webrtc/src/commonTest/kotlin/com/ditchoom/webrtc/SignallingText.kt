package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.sdp.AppliedSdpType
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList

/** The tests change the texts on their way, so they carry them as texts. */
internal suspend fun RtcPeerConnection.setLocalDescription(
    type: SdpType,
    sdp: String,
) = when (val applied = AppliedSdpType.of(type)) {
    null -> rollback()
    else -> setLocalDescription(Description.of(applied, sdp))
}

internal suspend fun RtcPeerConnection.setRemoteDescription(
    type: SdpType,
    sdp: String,
) = when (val applied = AppliedSdpType.of(type)) {
    null -> rollback()
    else -> setRemoteDescription(Description.of(applied, sdp))
}

/** A candidate for the one section there is. */
internal suspend fun RtcPeerConnection.addIceCandidate(
    line: String,
    generation: CandidateGeneration = CandidateGeneration.Untagged,
) = addIceCandidate(IceTrickle.Candidate(line, MediaSection.ByIndex(0), generation))

/** The lines among what it trickles. */
internal val RtcPeerConnection.candidateLines: Flow<String>
    get() = localIceCandidates.consumeAsFlow().filterIsInstance<IceTrickle.Candidate>().map { it.line }

internal suspend fun <E> EventQueue<E>.first(): E = consumeAsFlow().first()

internal suspend fun <E> EventQueue<E>.toList(): List<E> = consumeAsFlow().toList()

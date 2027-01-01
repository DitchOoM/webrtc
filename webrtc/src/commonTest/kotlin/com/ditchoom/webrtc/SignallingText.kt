package com.ditchoom.webrtc

import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.sdp.AppliedSdpType
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow

/** The tests change the texts on their way, so they carry them as texts. */
internal suspend fun PeerConnection.setLocalDescription(
    type: SdpType,
    sdp: String,
): Outcome<Unit, WebRtcFailure> =
    when (val applied = AppliedSdpType.of(type)) {
        null -> rollback()
        else -> setLocalDescription(Description.of(applied, sdp))
    }

internal suspend fun PeerConnection.setRemoteDescription(
    type: SdpType,
    sdp: String,
): Outcome<Unit, WebRtcFailure> =
    when (val applied = AppliedSdpType.of(type)) {
        null -> rollback()
        else -> setRemoteDescription(Description.of(applied, sdp))
    }

/** A candidate for the one section there is. */
internal suspend fun PeerConnection.addIceCandidate(
    line: String,
    generation: CandidateGeneration = CandidateGeneration.Untagged,
) = addIceCandidate(IceTrickle.Candidate(line, MediaSection.ByIndex.of(0).orFail(), generation))

/** The lines among what it trickles. */
internal val PeerConnection.candidateLines: Flow<String>
    get() = localIceCandidates.receiveAsFlow().filterIsInstance<IceTrickle.Candidate>().map { it.line }

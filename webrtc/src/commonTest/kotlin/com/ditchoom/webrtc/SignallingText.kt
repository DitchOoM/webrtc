package com.ditchoom.webrtc

import com.ditchoom.webrtc.sdp.AppliedSdpType
import com.ditchoom.webrtc.sdp.SdpType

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

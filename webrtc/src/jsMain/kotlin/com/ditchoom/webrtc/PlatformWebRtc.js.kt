package com.ditchoom.webrtc

internal actual fun platformWebRtc(config: WebRtcConfig): Platform =
    if (js("typeof RTCPeerConnection !== 'undefined'").unsafeCast<Boolean>()) {
        Platform.Has { scope, iceServers -> browserPeerConnection(scope) { JsPeer(iceServers, config.candidates) } }
    } else {
        Platform.HasNot(WebRtcUnavailable.NoBlockingKeyAgreement)
    }

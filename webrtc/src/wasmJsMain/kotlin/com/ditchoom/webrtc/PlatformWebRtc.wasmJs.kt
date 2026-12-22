package com.ditchoom.webrtc

internal actual fun platformWebRtc(config: WebRtcConfig): Platform =
    if (jsRtcPeerConnectionAvailable()) {
        Platform.Has { scope, iceServers -> browserPeerConnection(scope) { WasmPeer(iceServers, config.candidates) } }
    } else {
        Platform.HasNot(WebRtcUnavailable.NoDatagramTransport)
    }

package com.ditchoom.webrtc

import kotlinx.coroutines.CoroutineScope

/** wasm: a browser's own `RTCPeerConnection`. Outside a browser there is none, and there are no UDP sockets for a session of ours either. */
public actual fun peerConnectionSupport(): PeerConnectionSupport =
    if (jsRtcPeerConnectionAvailable()) {
        WasmJsBrowserSupport
    } else {
        PeerConnectionSupport.Unavailable(PeerConnectionUnavailableReason.NoDatagramTransport)
    }

private object WasmJsBrowserSupport : PeerConnectionSupport.BrowserDelegated {
    override fun create(
        scope: CoroutineScope,
        iceServers: List<IceServer>,
    ): RtcPeerConnection = BrowserPeerConnection(scope, WasmPeer(iceServers))
}

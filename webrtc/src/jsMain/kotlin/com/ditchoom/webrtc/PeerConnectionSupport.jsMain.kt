package com.ditchoom.webrtc

import kotlinx.coroutines.CoroutineScope

/** js: a browser's own `RTCPeerConnection`. Node has none, and no blocking key agreement for a session of ours either. */
public actual fun peerConnectionSupport(): PeerConnectionSupport =
    if (rtcPeerConnectionAvailable()) {
        JsBrowserSupport
    } else {
        PeerConnectionSupport.Unavailable(PeerConnectionUnavailableReason.NoBlockingKeyAgreement)
    }

private fun rtcPeerConnectionAvailable(): Boolean = js("typeof RTCPeerConnection !== 'undefined'").unsafeCast<Boolean>()

private object JsBrowserSupport : PeerConnectionSupport.BrowserDelegated {
    override fun create(
        scope: CoroutineScope,
        iceServers: List<IceServer>,
    ): RtcPeerConnection = BrowserPeerConnection(scope, JsPeer(iceServers))
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.sharedPortGathering
import com.ditchoom.webrtc.ice.systemIceGathering
import com.ditchoom.webrtc.ice.udpSharedPortNetwork

internal actual fun platformWebRtc(config: WebRtcConfig): Platform {
    val own = config.ownStack
    return when (val sockets = own.sockets) {
        WebRtcSockets.Own ->
            Platform.Has(
                OwnStack(config, UdpIceNetwork(own.bufferFactory)) { iceServers, offer, notice ->
                    systemIceGathering(iceServers, offer, onNotice = notice)
                },
            )
        is WebRtcSockets.On ->
            sockets.port.take(
                first = { port ->
                    Platform.Has(
                        OwnStack(config, udpSharedPortNetwork(port, own.bufferFactory)) { iceServers, offer, notice ->
                            sharedPortGathering(port.local, iceServers, offer, onNotice = notice)
                        },
                    )
                },
                later = { Platform.HasNot(WebRtcUnavailable.PortTaken) },
            )
    }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.sharedPortGathering
import com.ditchoom.webrtc.ice.systemIceGathering
import com.ditchoom.webrtc.ice.udpSharedPortNetwork

internal actual fun platformWebRtc(config: WebRtcConfig): Platform {
    val own = config.ownStack
    return Platform.Has(
        when (val sockets = own.sockets) {
            WebRtcSockets.Own ->
                OwnStack(config, UdpIceNetwork(own.bufferFactory)) { iceServers, offer, notice ->
                    systemIceGathering(iceServers, offer, onNotice = notice)
                }
            is WebRtcSockets.On -> {
                val port = sockets.port.take()
                OwnStack(config, udpSharedPortNetwork(port, own.bufferFactory)) { iceServers, offer, notice ->
                    sharedPortGathering(port.local, iceServers, offer, onNotice = notice)
                }
            }
        },
    )
}

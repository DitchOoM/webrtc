package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.systemIceGathering

internal actual fun platformWebRtc(config: WebRtcConfig): Platform {
    val gathering = OwnStackGathering { iceServers, offer, notice -> systemIceGathering(iceServers, offer, onNotice = notice) }
    return Platform.Has(OwnStack(config, UdpIceNetwork(config.ownStack.bufferFactory), gathering))
}

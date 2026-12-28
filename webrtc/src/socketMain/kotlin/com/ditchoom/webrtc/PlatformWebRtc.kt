package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.IcePorts
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.sharedPortGathering
import com.ditchoom.webrtc.ice.systemIceGathering
import com.ditchoom.webrtc.ice.udpSharedPortNetwork

internal actual fun platformWebRtc(config: WebRtcConfig): Platform {
    val own = config.ownStack
    return when (val sockets = own.sockets) {
        WebRtcSockets.Own -> ownSockets(config, IcePorts.OfTheSystem)
        is WebRtcSockets.OwnIn -> ownSockets(config, sockets.ports)
        is WebRtcSockets.On ->
            sockets.port.take(
                first = { port ->
                    Platform.Has(
                        // A server's: its one port stays where it is, whatever networks come and go.
                        OwnStack(
                            config,
                            udpSharedPortNetwork(port, own.bufferFactory),
                            { WatchedNetwork.None },
                        ) { iceServers, offer, notice ->
                            sharedPortGathering(port.local, iceServers, offer, onNotice = notice)
                        },
                    )
                },
                later = { Platform.HasNot(WebRtcUnavailable.PortTaken) },
            )
    }
}

private fun ownSockets(
    config: WebRtcConfig,
    ports: IcePorts,
): Platform =
    Platform.Has(
        OwnStack(config, UdpIceNetwork(config.ownStack.bufferFactory, ports), WatchedNetwork::ofTheSystem) { iceServers, offer, notice ->
            systemIceGathering(iceServers, offer, onNotice = notice)
        },
    )

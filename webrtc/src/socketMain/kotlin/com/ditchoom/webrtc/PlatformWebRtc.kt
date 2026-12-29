package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.HostAddresses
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
                    val addresses = config.addresses()
                    Platform.Has(
                        // A server's: its one port stays where it is, whatever networks come and go.
                        OwnStack(
                            config,
                            udpSharedPortNetwork(port, own.bufferFactory, addresses),
                            { WatchedNetwork.None },
                        ) { iceServers, offer, notice ->
                            sharedPortGathering(port.local, addresses, iceServers, offer, onNotice = notice)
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
): Platform {
    val addresses = config.addresses()
    val network = UdpIceNetwork(config.ownStack.bufferFactory, ports, addresses)
    return Platform.Has(
        OwnStack(config, network, { WatchedNetwork.of(addresses.value.watch()) }) { iceServers, offer, notice ->
            systemIceGathering(addresses, iceServers, offer, onNotice = notice)
        },
    )
}

/** One for all that gathers, watches and opens sockets. The network closes them. */
private fun WebRtcConfig.addresses(): Lazy<HostAddresses> = lazy { HostAddresses.ofTheSystem(ownStack.networks, ownStack.aroundVpn) }

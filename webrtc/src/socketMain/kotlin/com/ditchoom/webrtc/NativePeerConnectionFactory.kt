package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.UdpIceNetwork
import com.ditchoom.webrtc.ice.networkBuffer
import com.ditchoom.webrtc.ice.systemIceGathering
import kotlinx.coroutines.CoroutineScope

/**
 * A [RtcPeerConnection] over this host's own UDP sockets, with everything a session needs set up: an end on each interface, STUN and
 * TURN from [iceServers], a certificate of its own.
 *
 * ```kotlin
 * val pc = nativePeerConnection(scope, listOf(IceServer("turn:turn.example.org", "user", "credential")))
 * ```
 *
 * With [mdns] on, as in a browser, the peer is told a `<uuid>.local` name in place of each host address (RFC 8828). An address that
 * can get no name is left out and reported in [NativePeerConnection.diagnostics], never told instead. **Sockets have no multicast
 * groups yet, so no address gets a name today**: until they do, a session needs a STUN or TURN server, or [mdns] off.
 *
 * @param offer [CandidateOffer.RelayedOnly] keeps every address of this host from the peer and needs a TURN server.
 * @param bufferFactory memory for every layer, in place of the ones [config] names. It must be memory the platform can send from, as
 *   [networkBuffer] is; a process that lives long passes a pool of it.
 * @param network the sockets. One [UdpIceNetwork] can serve any number of sessions.
 * @param onGatheringNotice what a gathering plan had to leave out: a server that cannot be used, a name that does not resolve. What
 *   goes wrong with the ends themselves is in [NativePeerConnection.diagnostics].
 */
public fun nativePeerConnection(
    scope: CoroutineScope,
    iceServers: List<IceServer> = emptyList(),
    offer: CandidateOffer = CandidateOffer.All,
    mdns: Boolean = true,
    config: PeerConnectionConfig = PeerConnectionConfig(),
    bufferFactory: BufferFactory = networkBuffer(),
    network: IceNetwork = UdpIceNetwork(bufferFactory),
    onGatheringNotice: (IceGatheringNotice) -> Unit = {},
): NativePeerConnection {
    val oneFactory =
        config.copy(
            iceConfig = config.iceConfig.copy(bufferFactory = bufferFactory),
            sctpConfig = config.sctpConfig.copy(bufferFactory = bufferFactory),
        )
    return NativePeerConnection(
        scope = scope,
        network = network,
        gathering = systemIceGathering(iceServers, offer, onNotice = onGatheringNotice),
        dtls = PureKotlinDtls(DtlsConfig(bufferFactory = bufferFactory)),
        config = if (mdns) oneFactory.withMulticastMdns(MdnsEndpoint(scope, network, factory = bufferFactory)) else oneFactory,
    )
}

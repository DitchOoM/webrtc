package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.IceServer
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
 * ## What the peer learns
 *
 * By default, every address of this host, as other native stacks tell them: a connection on a local network then works without a
 * server. Whoever reads the signalling reads them too. [names] and [offer] change that:
 * - [HostNames.Published]: names in place of the addresses, as in a browser. STUN still tells the address the outside sees.
 * - [CandidateOffer.RelayedOnly]: no address of this host at all. Everything goes through a TURN server, which is then required.
 *
 * ## What it costs
 *
 * Each open session holds one thread of the platform's I/O pool, which sleeps while the session has nothing to do; the application's
 * own threads are never blocked. That is nothing on a phone and adds up on a server with thousands of sessions.
 *
 * @param names whether this host is named or addressed. [config]'s own resolver and advertiser are used with [HostNames.Off] only.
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
    names: HostNames = HostNames.ResolvedOnly,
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
    val sessionNames = SessionNames(scope, network, bufferFactory)
    val session =
        NativePeerConnection(
            scope = scope,
            network = network,
            gathering = systemIceGathering(iceServers, offer, onNotice = onGatheringNotice),
            dtls = PureKotlinDtls(DtlsConfig(bufferFactory = bufferFactory)),
            config =
                when (names) {
                    HostNames.Off -> oneFactory
                    HostNames.ResolvedOnly -> oneFactory.copy(mdnsResolver = sessionNames, mdnsAdvertising = MdnsAdvertisePolicy.Disabled)
                    HostNames.Published ->
                        oneFactory.copy(mdnsResolver = sessionNames, mdnsAdvertising = MdnsAdvertisePolicy.Advertise(sessionNames))
                },
        )
    sessionNames.belongTo(session)
    return session
}

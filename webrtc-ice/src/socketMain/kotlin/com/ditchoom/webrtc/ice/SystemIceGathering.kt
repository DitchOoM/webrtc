@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * The [IceGatheringPolicy] an application uses: an end on each address of this host, and the servers of [iceServers].
 *
 * ```kotlin
 * val network = UdpIceNetwork() // one for the process: its threads end with network.close()
 * val pc = NativePeerConnection(scope, network, systemIceGathering(iceServers))
 * ```
 *
 * Interfaces and names are read again for every plan: an ICE restart exists because they may have changed (RFC 8445 section 9). Ports
 * are the system's choice, because the ends of the outgoing generation are still open while the new one gathers.
 *
 * Loopback is left out unless [includeLoopback]. IPv6 link-local addresses always are: a candidate has no place for the zone without
 * which they mean nothing (RFC 4007).
 *
 * Nothing here throws. What could not be used is told to [onNotice], and the rest of the plan stands.
 */
@InternalIceApi
public fun systemIceGathering(
    iceServers: List<IceServer> = emptyList(),
    offer: CandidateOffer = CandidateOffer.All,
    enumerator: InterfaceEnumerator = systemInterfaceEnumerator(),
    includeLoopback: Boolean = false,
    onNotice: (IceGatheringNotice) -> Unit = {},
): IceGatheringPolicy =
    IceGatheringPolicy {
        val servers = resolve(iceServers, onNotice)
        val hosts =
            when (val snapshot = withContext(blockingThreads) { enumerator.enumerate() }) {
                is InterfaceSnapshot.Unavailable -> {
                    onNotice(IceGatheringNotice.InterfacesUnavailable(snapshot.reason))
                    emptyList()
                }
                is InterfaceSnapshot.Enumerated -> snapshot.interfaces.gatherable(includeLoopback)
            }
        GatherPlan(hosts, servers.stun, servers.turn, offer)
    }

private class Servers {
    val stun = ArrayList<TransportAddress>()
    val turn = ArrayList<TurnServer>()
}

private suspend fun resolve(
    iceServers: List<IceServer>,
    onNotice: (IceGatheringNotice) -> Unit,
): Servers {
    val servers = Servers()
    for (server in iceServers) {
        for ((index, parsed) in server.parseUrls().withIndex()) {
            val url = server.urls[index]
            when (parsed) {
                is IceServerUrl.Unsupported -> onNotice(IceGatheringNotice.ServerUrlRejected(parsed.url, parsed.reason))
                is IceServerUrl.Stun -> resolve(url, parsed.host, parsed.port, onNotice) { servers.stun += it }
                is IceServerUrl.Turn ->
                    when (val credentials = server.credentials) {
                        IceServerCredentials.None -> onNotice(IceGatheringNotice.ServerCredentialMissing(url))
                        is IceServerCredentials.LongTerm ->
                            resolve(url, parsed.host, parsed.port, onNotice) {
                                servers.turn += TurnServer(it, credentials.username, credentials.credential)
                            }
                    }
            }
        }
    }
    return servers
}

private suspend fun resolve(
    url: String,
    host: String,
    port: Int,
    onNotice: (IceGatheringNotice) -> Unit,
    use: (TransportAddress) -> Unit,
) {
    val address =
        try {
            PeerKey.of(UdpSocket.resolve(Host(host), Port(port))).toTransportAddress()
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
        ) {
            // The resolvers of the platforms share no failure type. Which server is missing is what the application can act on.
            return onNotice(IceGatheringNotice.ServerUnresolved(url))
        }
    use(address)
}

/** One end per address, whatever number of interfaces hold it, on a port of the system's choice. */
private fun List<LocalInterface>.gatherable(includeLoopback: Boolean): List<TransportAddress> =
    map { it.address.ip }
        .distinct()
        .filter { (includeLoopback || !it.isLoopback) && !it.isLinkLocalV6 }
        .map { TransportAddress(it, 0u) }

internal val IpAddress.isLoopback: Boolean
    get() =
        when (this) {
            is IpAddress.V4 -> bits shr 24 == 127u
            is IpAddress.V6 -> hi == 0uL && lo == 1uL
        }

/** `fe80::/10` (RFC 4291 section 2.5.6). */
internal val IpAddress.isLinkLocalV6: Boolean
    get() = this is IpAddress.V6 && hi shr 54 == 0x3FAuL

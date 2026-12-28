package com.ditchoom.webrtc.ice

import com.ditchoom.address.Host
import com.ditchoom.address.HostParse
import com.ditchoom.transport.HostResolver
import com.ditchoom.transport.Resolution
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
 * This host's addresses do not wait for the name of a server ([GatherPlan.later]). An address the host gets later is gathered on as well
 * ([GatherPlan.newAddresses]), where somebody watches for it.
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
    resolver: HostResolver = HostResolver.platform(),
    onNotice: (IceGatheringNotice) -> Unit = {},
): IceGatheringPolicy =
    IceGatheringPolicy {
        val servers = known(iceServers, onNotice)
        val interfaces =
            when (val snapshot = withContext(blockingThreads) { enumerator.enumerate() }) {
                is InterfaceSnapshot.Unavailable -> {
                    onNotice(IceGatheringNotice.InterfacesUnavailable(snapshot.reason))
                    emptyList()
                }
                is InterfaceSnapshot.Enumerated -> snapshot.interfaces
            }
        val later = if (servers.named.isEmpty()) LaterServers.None else LaterServers.LookedUp { resolver.each(servers.named, onNotice, it) }
        GatherPlan(
            interfaces.gatherable(includeLoopback),
            servers.stun,
            servers.turn,
            offer,
            later,
            NewAddresses.GetAnEnd(),
            interfaces,
        )
    }

/** A server that has a name in place of an address, and what it is once that is known. */
private class Named(
    val url: String,
    val host: Host.Name,
    val at: (IpAddress) -> FoundServer,
)

private class Servers {
    val stun = ArrayList<TransportAddress>()
    val turn = ArrayList<TurnServer>()
    val named = ArrayList<Named>()

    fun add(server: FoundServer) {
        when (server) {
            is FoundServer.Stun -> stun += server.address
            is FoundServer.Turn -> turn += server.server
        }
    }
}

private fun known(
    iceServers: List<IceServer>,
    onNotice: (IceGatheringNotice) -> Unit,
): Servers {
    val servers = Servers()

    fun add(
        url: String,
        host: String,
        at: (IpAddress) -> FoundServer,
    ) {
        when (val parsed = Host.parse(host)) {
            is HostParse.Invalid -> onNotice(IceGatheringNotice.ServerUnresolved(url))
            is HostParse.Parsed ->
                when (val named = parsed.host) {
                    is Host.Literal -> servers.add(at(named.address.asOurs()))
                    is Host.Name -> servers.named += Named(url, named, at)
                }
        }
    }
    for (server in iceServers) {
        for ((index, parsed) in server.parseUrls().withIndex()) {
            val url = server.urls[index]
            when (parsed) {
                is IceServerUrl.Unsupported -> onNotice(IceGatheringNotice.ServerUrlRejected(parsed.url, parsed.reason))
                is IceServerUrl.Stun -> add(url, parsed.host) { FoundServer.Stun(TransportAddress(it, parsed.port.toUShort())) }
                is IceServerUrl.Turn ->
                    when (val credentials = server.credentials) {
                        IceServerCredentials.None -> onNotice(IceGatheringNotice.ServerCredentialMissing(url))
                        is IceServerCredentials.LongTerm ->
                            add(url, parsed.host) {
                                FoundServer.Turn(
                                    TurnServer(TransportAddress(it, parsed.port.toUShort()), credentials.username, credentials.credential),
                                )
                            }
                    }
            }
        }
    }
    return servers
}

/**
 * Looks all of [named] up at the same time, so that a name nobody answers for holds up no other, and hands [found] one address of each family that
 * each has: a server is reached over IPv4 and over IPv6 alike, and tells of each.
 */
private suspend fun HostResolver.each(
    named: List<Named>,
    onNotice: (IceGatheringNotice) -> Unit,
    found: (FoundServer) -> Unit,
) = coroutineScope {
    for ((name, servers) in named.groupBy { it.host }) {
        launch {
            val addresses =
                when (val answer = resolve(name)) {
                    is Resolution.Resolved -> answer.candidates.distinctBy { it.family }
                    is Resolution.NoAddress, is Resolution.Failed -> emptyList()
                }
            // Which server is missing is what the application can act on.
            for (server in servers) {
                if (addresses.isEmpty()) onNotice(IceGatheringNotice.ServerUnresolved(server.url))
                for (address in addresses) found(server.at(address.asOurs()))
            }
        }
    }
}

/** One end per address, whatever number of interfaces hold it, on a port of the system's choice. */
private fun List<LocalInterface>.gatherable(includeLoopback: Boolean): List<TransportAddress> =
    map { it.address.ip }
        .distinct()
        .filter { (includeLoopback || !it.isLoopback) && !it.isLinkLocalV6 }
        .map { TransportAddress(it, 0u) }

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.MdnsAdvertisement
import com.ditchoom.webrtc.ice.MdnsAdvertiser
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.ice.MdnsHostName
import com.ditchoom.webrtc.ice.MdnsNameCheck
import com.ditchoom.webrtc.ice.MdnsResolution
import com.ditchoom.webrtc.ice.MdnsResolver
import com.ditchoom.webrtc.stun.IpAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a session does with `<uuid>.local` names (RFC 8828): the ones it tells its peer, and the ones its peer tells. */
public sealed interface HostNames {
    /**
     * The peer is told a name in place of each address of this host, as a browser does, and its names are looked up. An address that
     * can get no name is left out and reported in [RtcPeerConnection.diagnostics]; it is never told instead.
     *
     * Names travel by multicast. On Android the application holds a `WifiManager.MulticastLock`; on iOS, tvOS and watchOS it needs the
     * multicast networking entitlement. Without them the peer is told names it cannot look up, which the session finds out as far as it can
     * and reports as [SessionDiagnostic.HostNameDoubtful].
     */
    public data object Published : HostNames

    /** The peer is told this host's addresses as they are. Its own names are looked up, so a browser can be reached. */
    public data object ResolvedOnly : HostNames

    /** The peer is told this host's addresses as they are, and its names are ignored. Nothing of mDNS is sent. */
    public data object Off : HostNames
}

/**
 * The names of one session. Their endpoint, which has a loop and an end on the network, exists from the first name that is asked for
 * and goes with the session: most sessions never need one.
 */
internal class SessionNames(
    private val scope: CoroutineScope,
    private val network: IceNetwork,
    private val factory: BufferFactory,
) : MdnsResolver,
    MdnsAdvertiser {
    private sealed interface Endpoint {
        data object NotNeededYet : Endpoint

        class Open(
            val mdns: MdnsEndpoint,
        ) : Endpoint
    }

    private val session = CompletableDeferred<RtcPeerConnection>()
    private val opening = Mutex()
    private var endpoint: Endpoint = Endpoint.NotNeededYet

    fun belongTo(session: RtcPeerConnection) {
        this.session.complete(session)
    }

    private suspend fun open(): MdnsEndpoint =
        opening.withLock {
            when (val e = endpoint) {
                is Endpoint.Open -> e.mdns
                Endpoint.NotNeededYet -> {
                    val life = Job(scope.coroutineContext[Job])
                    scope.launch {
                        try {
                            session.await().connectionState.first { it == PeerConnectionState.Closed }
                        } finally {
                            life.cancel()
                        }
                    }
                    MdnsEndpoint(scope + life, network, factory = factory).also { endpoint = Endpoint.Open(it) }
                }
            }
        }

    override suspend fun resolve(hostname: String): MdnsResolution = open().resolve(hostname)

    override suspend fun advertise(address: IpAddress): MdnsAdvertisement = open().advertise(address)

    override suspend fun check(name: MdnsHostName): MdnsNameCheck = open().check(name)
}

package com.ditchoom.webrtc

/**
 * What a session does with `<uuid>.local` names (RFC 8828): the ones it could tell its peer in place of this host's addresses, and the ones its
 * peer tells. This is for the platforms where this library is the stack; in a browser the browser decides, and most tell names.
 */
public sealed interface HostNames {
    /**
     * The peer, and whoever carries the signalling, is told this host's addresses as they are, also those of its local network. That needs nothing.
     *
     * A name the peer tells is looked up by multicast, for which an application on Android holds a `WifiManager.MulticastLock` and one on iOS, tvOS
     * and watchOS has the multicast networking entitlement. Without them the name is not found and [SessionDiagnostic.NameUnresolved] says so. Nothing
     * waits for it: the peer comes to the addresses it was told, and is answered there. No socket for multicast is opened before a name arrives.
     */
    public data object ResolvedOnly : HostNames

    /**
     * The peer is told a random name in place of each address, as a browser does, so nobody learns an address who is not on its network. That needs
     * multicast on both hosts: on Android the lock, on iOS, tvOS and watchOS the entitlement, as with [ResolvedOnly], and here a session on the same
     * network may not connect without them.
     *
     * An address that can get no name is left out and reported in [PeerConnection.diagnostics]; it is never told instead. Names that nobody will find
     * are reported as far as this host can tell ([SessionDiagnostic.HostNameDoubtful]), and a session that failed because no address was told says so
     * ([PeerConnectionFailureReason.HostAddressesWithheld]). The peer's names are looked up as well.
     */
    public data object Published : HostNames

    /** The peer is told this host's addresses as they are, and its names are ignored. Nothing of mDNS is sent. */
    public data object Off : HostNames

    public companion object {
        /** What a connection does unless [OwnStackConfig.hostNames] says otherwise. */
        public val Default: HostNames = ResolvedOnly
    }
}

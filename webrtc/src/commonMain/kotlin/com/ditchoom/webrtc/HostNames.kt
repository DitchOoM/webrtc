package com.ditchoom.webrtc

/** What a session does with `<uuid>.local` names (RFC 8828): the ones it tells its peer, and the ones its peer tells. */
public sealed interface HostNames {
    /**
     * The peer is told a name in place of each address of this host, as a browser does, and its names are looked up. An address that
     * can get no name is left out and reported in [RtcPeerConnection.diagnostics]; it is never told instead, because that is a decision about
     * privacy and the application's to take: `ownStack { hostNames = HostNames.ResolvedOnly }`. A session that failed because no address could
     * be told says so ([PeerConnectionFailureReason.HostAddressesWithheld]).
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

    public companion object {
        /** What a connection does unless [OwnStackConfig.hostNames] says otherwise. */
        public val Default: HostNames = Published
    }
}

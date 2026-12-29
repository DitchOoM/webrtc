package com.ditchoom.webrtc.ice

/**
 * Whether a connection keeps a second way to its peer ready beside the one in use, so that its data can go there at once when that one dies.
 *
 * Without one the data waits until the peer has answered an offer, which goes through the application's signalling: that needs a network that works as
 * well, and takes a round trip to the application's server at least.
 */
public sealed interface SecondRoute {
    /**
     * It does, where this host has another address from which the peer answers: on another network than the one in use if there is one, and otherwise
     * another address on the same (IPv6 beside IPv4), directly or over a relay of ours there. All other sockets are closed as under [None].
     *
     * The second way is asked every 20 to 25 seconds whether it still answers, because routers forget one that is quiet for 30. That is about 160
     * questions and as many answers an hour, some 40 kB together with their headers. On a phone it takes a network that the system has up anyway: none is
     * switched on for it, and while the default network is a VPN none beside it is used. A host with one address has no second way, and sends nothing more than before.
     *
     * One that does not answer any more gives way to another that may. Where there is none it is asked once a minute whether its network is back, with three
     * requests at most, if the peer has ever answered at that address. A way that was left because it fell silent is such a one.
     *
     * The data goes there when the way in use counts as silent and the second one has answered since, or at once when the address under the way in use is
     * gone. The application is asked for an offer after that as before, for the peers that do not follow by themselves and for a new second way.
     */
    public data object Ready : SecondRoute

    /** Every socket but that of the way in use is closed three seconds after it was found (RFC 8445 section 8.3). When it dies only an offer helps. */
    public data object None : SecondRoute
}

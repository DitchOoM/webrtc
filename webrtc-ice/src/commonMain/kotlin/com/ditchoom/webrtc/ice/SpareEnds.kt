package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.TransportAddress

/** An end of this host that a session has open. */
@InternalIceApi
public sealed interface OpenEnd {
    /** Where its socket is on this host. */
    public val local: TransportAddress

    /** The network its socket is on. */
    public val network: AddressNetwork

    /** What a candidate on it has as its base (RFC 8445 section 5.1.1). */
    public val base: TransportAddress

    @InternalIceApi
    public class Host(
        override val local: TransportAddress,
        override val network: AddressNetwork,
    ) : OpenEnd {
        override val base: TransportAddress get() = local

        override fun toString(): String = "Host($local, $network)"
    }

    /** A relay's address on a TURN server, which is spoken to from [local]. */
    @InternalIceApi
    public class Relay(
        override val local: TransportAddress,
        public val relayed: TransportAddress,
        override val network: AddressNetwork,
    ) : OpenEnd {
        override val base: TransportAddress get() = relayed

        override fun toString(): String = "Relay($relayed from $local, $network)"
    }
}

/**
 * Which ends stay open beside those the session needs, once ICE has settled on a pair. RFC 8445 section 8.3 lets an agent free the others three seconds
 * after that, and [None] does: a host with many addresses has as many sockets for each session until then.
 *
 * It is asked on the loop, once for each end that is not needed any more. An end it keeps stays with its candidates and pairs until its address goes, a
 * restart has replaced its generation or the session is over. Nothing is sent from it by itself: whoever wants a path kept ready asks its pairs.
 */
@InternalIceApi
public fun interface SpareEnds {
    /** Those of [unneeded] that stay open. [needed] are the bases the session goes on with. */
    public fun kept(
        unneeded: List<OpenEnd>,
        needed: Set<TransportAddress>,
    ): Collection<OpenEnd>

    @InternalIceApi
    public companion object {
        /** All that is not needed is closed. */
        public val None: SpareEnds = SpareEnds { _, _ -> emptyList() }
    }
}

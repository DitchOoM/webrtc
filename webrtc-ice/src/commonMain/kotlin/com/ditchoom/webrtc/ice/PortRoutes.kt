package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.TransportAddress

/**
 * What a session tells the network its ends are on about who may reach it. A network that gives each end a socket of its own has no use for it. One
 * whose sessions share a socket ([SharedPortNetwork]) finds the session a datagram is for by it. Called on the session's loop, or before that runs.
 */
@InternalIceApi
public interface PortRoutes {
    /** A generation of the session has begun: a check that names [ufrag] is for this session. */
    public fun begins(ufrag: Ufrag)

    /** The generation of [ufrag] is over and answers nobody any more. */
    public fun ends(ufrag: Ufrag)

    /** The peer has shown to be at [peer], [by] a message with valid integrity that came from there. Told again each time it does. */
    public fun shown(
        peer: TransportAddress,
        by: ShownBy,
    )

    /** Every end has a socket of its own, and whatever arrives there is this session's. */
    @InternalIceApi
    public object OwnSockets : PortRoutes {
        override fun begins(ufrag: Ufrag): Unit = Unit

        override fun ends(ufrag: Ufrag): Unit = Unit

        override fun shown(
            peer: TransportAddress,
            by: ShownBy,
        ): Unit = Unit
    }
}

/** How a peer showed where it is. */
@InternalIceApi
public enum class ShownBy {
    /** By a check of its own. The credentials are the peer's, but the source of a datagram can be written by anybody who has them. */
    Check,

    /** By the answer to a check of ours. That was sent to the address, so whoever answers it receives there. */
    Answer,
}

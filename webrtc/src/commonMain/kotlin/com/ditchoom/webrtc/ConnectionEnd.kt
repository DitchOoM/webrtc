package com.ditchoom.webrtc

/**
 * How a connection came to its end. The first end stands: closing one that has failed or that the peer has closed does not change it.
 * It is the fact that [Ended] holds, and what [PeerConnectionState.Closed] and [PeerConnectionState.Failed] are made of.
 */
public sealed interface ConnectionEnd {
    /** In order: by this side with [PeerConnection.close] or the end of its scope, or by the peer after everything it had sent arrived. */
    public class Closed(
        public val by: Side,
    ) : ConnectionEnd {
        override fun equals(other: Any?): Boolean = other is Closed && other.by == by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Closed(by=$by)"
    }

    /** It failed for good, for [why]. */
    public class Failed(
        public val why: PeerConnectionFailureReason,
    ) : ConnectionEnd {
        override fun equals(other: Any?): Boolean = other is Failed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failed(why=$why)"
    }
}

/** The end [this] state is, which must be a last one. */
internal fun PeerConnectionState.end(): ConnectionEnd =
    when (this) {
        is PeerConnectionState.Closed -> ConnectionEnd.Closed(by)
        is PeerConnectionState.Failed -> ConnectionEnd.Failed(why)
        else -> ConnectionEnd.Closed(Side.Here)
    }

internal fun ConnectionEnd.state(): PeerConnectionState =
    when (this) {
        is ConnectionEnd.Closed -> PeerConnectionState.Closed(by)
        is ConnectionEnd.Failed -> PeerConnectionState.Failed(why)
    }

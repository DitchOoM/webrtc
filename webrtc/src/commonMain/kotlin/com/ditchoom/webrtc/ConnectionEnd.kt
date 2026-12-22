package com.ditchoom.webrtc

/** How a connection came to its end. The first end stands: closing one that has failed or that the peer has closed does not change it. */
internal sealed interface ConnectionEnd {
    /** This side closed it: [RtcPeerConnection.close], or the end of its scope. */
    data object ClosedHere : ConnectionEnd

    /** The peer closed it in order, after everything it had sent arrived. */
    data object ClosedByPeer : ConnectionEnd

    /** It failed for good, for [reason]. */
    class Failed(
        val why: PeerConnectionFailureReason,
    ) : ConnectionEnd {
        override fun equals(other: Any?): Boolean = other is Failed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failed(why=$why)"
    }
}

/** The end [this] state is, which must be a last one. */
internal fun PeerConnectionState.end(): ConnectionEnd =
    when (this) {
        PeerConnectionState.Closed.ByPeer -> ConnectionEnd.ClosedByPeer
        is PeerConnectionState.Failed -> ConnectionEnd.Failed(why)
        else -> ConnectionEnd.ClosedHere
    }

internal fun ConnectionEnd.state(): PeerConnectionState =
    when (this) {
        ConnectionEnd.ClosedHere -> PeerConnectionState.Closed.Here
        ConnectionEnd.ClosedByPeer -> PeerConnectionState.Closed.ByPeer
        is ConnectionEnd.Failed -> PeerConnectionState.Failed(why)
    }

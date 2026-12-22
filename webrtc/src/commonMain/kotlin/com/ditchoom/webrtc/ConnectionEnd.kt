package com.ditchoom.webrtc

/** How a connection came to its end. The first end stands: closing one that has failed or that the peer has closed does not change it. */
public sealed interface ConnectionEnd {
    /** This side closed it: [RtcPeerConnection.close], or the end of its scope. */
    public data object ClosedHere : ConnectionEnd

    /** The peer closed it in order, after everything it had sent arrived. */
    public data object ClosedByPeer : ConnectionEnd

    /** It failed for good, for [reason]. */
    public class Failed(
        public val reason: PeerConnectionFailureReason,
    ) : ConnectionEnd {
        override fun equals(other: Any?): Boolean = other is Failed && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Failed(reason=$reason)"
    }
}

/** The end [this] state is, which must be a last one. */
internal fun PeerConnectionState.end(): ConnectionEnd =
    when (this) {
        PeerConnectionState.Closed.ByPeer -> ConnectionEnd.ClosedByPeer
        is PeerConnectionState.Failed -> ConnectionEnd.Failed(reason)
        else -> ConnectionEnd.ClosedHere
    }

internal fun ConnectionEnd.state(): PeerConnectionState =
    when (this) {
        ConnectionEnd.ClosedHere -> PeerConnectionState.Closed.Here
        ConnectionEnd.ClosedByPeer -> PeerConnectionState.Closed.ByPeer
        is ConnectionEnd.Failed -> PeerConnectionState.Failed(reason)
    }

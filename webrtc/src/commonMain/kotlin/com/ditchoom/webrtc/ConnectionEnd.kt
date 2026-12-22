package com.ditchoom.webrtc

/** How a connection came to its end. The first end stands: closing one that has failed or that the peer has closed does not change it. */
internal sealed interface ConnectionEnd {
    /** In order: by this side with [PeerConnection.close] or the end of its scope, or by the peer after everything it had sent arrived. */
    data class Closed(
        val by: Side,
    ) : ConnectionEnd

    /** It failed for good, for [why]. */
    data class Failed(
        val why: PeerConnectionFailureReason,
    ) : ConnectionEnd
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

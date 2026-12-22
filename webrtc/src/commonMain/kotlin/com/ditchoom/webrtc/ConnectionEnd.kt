package com.ditchoom.webrtc

/** How a connection came to its end. */
public sealed interface ConnectionEnd {
    /** It was closed, here or by the peer. */
    public data object Closed : ConnectionEnd

    /** It failed for good, for [reason]. */
    public class Failed(
        public val reason: PeerConnectionFailureReason,
    ) : ConnectionEnd {
        override fun equals(other: Any?): Boolean = other is Failed && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Failed(reason=$reason)"
    }
}

internal fun PeerConnectionState.end(): ConnectionEnd =
    if (this is PeerConnectionState.Failed) ConnectionEnd.Failed(reason) else ConnectionEnd.Closed

/**
 * The connection is over, and whatever was asked of it cannot be had any more (W3C `InvalidStateError` of a closed connection). Every call
 * says it with this one type; the exceptions of a data channel that ended with its connection have it as their cause.
 */
public class PeerConnectionClosedException(
    public val end: ConnectionEnd,
) : IllegalStateException("the peer connection is over: $end")

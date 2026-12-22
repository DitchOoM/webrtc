package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.MdnsDeclineReason
import com.ditchoom.webrtc.sctp.association.SctpFailureReason

/**
 * The exhaustive, typed cause of a WebRTC session failure. It composes the sub-layer sealed reasons
 * unchanged ([IceFailureReason], [DtlsFailureReason], [SctpFailureReason]) rather than flattening them,
 * so a caller recovers the exact ICE/DTLS/SCTP condition, and `when` is exhaustive at every level
 * (DESIGN §3/§6). This realizes "typed errors, never stringly" (directive #3) at the session boundary.
 */
public sealed interface PeerConnectionFailureReason {
    /** One-line summary for the exception message; the sealed value is the API surface. */
    public val description: String

    /** There is no way to the peer. It is no end yet: see [PeerConnectionState.Lost]. */
    public sealed interface NoPath : PeerConnectionFailureReason

    /** ICE never produced (or lost) a usable candidate pair (RFC 8445 / RFC 7675). */
    public class Ice(
        public val why: IceFailureReason,
    ) : NoPath {
        override val description: String get() = "ICE failed: $why"

        override fun equals(other: Any?): Boolean = other is Ice && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Ice(why=$why)"
    }

    /**
     * There is no way to the peer, and it was never told an address of this host, which is why it could not find one: see [why]. [HostNames] is the
     * setting that hides them, and with `ownStack { hostNames = HostNames.ResolvedOnly }` they are told; a STUN or TURN server helps as well.
     * [ice] is what came of it.
     */
    public class HostAddressesWithheld(
        public val why: WithheldReason,
        public val ice: IceFailureReason,
    ) : NoPath {
        override val description: String
            get() = "no address of this host was told to the peer ($why); HostNames.ResolvedOnly tells the addresses"

        override fun equals(other: Any?): Boolean = other is HostAddressesWithheld && other.why == why && other.ice == ice

        override fun hashCode(): Int = why.hashCode() * 31 + ice.hashCode()

        override fun toString(): String = "HostAddressesWithheld(why=$why, ice=$ice)"
    }

    /**
     * The DTLS handshake over the selected pair failed, or its `a=fingerprint` check did. The
     * webrtc-dtls layer owns this vocabulary — including the RFC 8122 fingerprint verdicts, which the
     * session driver makes because the sans-io engine is signaling-agnostic (see [DtlsFailureReason]).
     */
    public class Dtls(
        public val why: DtlsFailureReason,
    ) : PeerConnectionFailureReason {
        override val description: String get() = "DTLS failed: $why"

        override fun equals(other: Any?): Boolean = other is Dtls && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Dtls(why=$why)"
    }

    /** The SCTP association aborted or never established (RFC 4960 / RFC 3758). */
    public class Sctp(
        public val why: SctpFailureReason,
    ) : PeerConnectionFailureReason {
        override val description: String get() = "SCTP failed: $why"

        override fun equals(other: Any?): Boolean = other is Sctp && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Sctp(why=$why)"
    }

    /** A browser has given up on the way to the peer, and does not say why. */
    public data object BrowserFailed : NoPath {
        override val description: String get() = "the browser found no way to the peer"
    }

    /** Something in this library or in memory it was given threw [cause], and the session could not go on. */
    public class Internal(
        public val cause: Throwable,
    ) : PeerConnectionFailureReason {
        override val description: String get() = "WebRTC failed inside: $cause"

        override fun toString(): String = "Internal(cause=$cause)"
    }
}

/** What the peer was told in place of this host's addresses. */
public sealed interface WithheldReason {
    /** `<uuid>.local` names and nothing else. The peer reaches this host by them only when both are heard by multicast on one network. */
    public data object OnlyNames : WithheldReason

    /** Nothing: no name could be had, for [why]. */
    public class NoNames(
        public val why: MdnsDeclineReason,
    ) : WithheldReason {
        override fun equals(other: Any?): Boolean = other is NoNames && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "NoNames(why=$why)"
    }
}

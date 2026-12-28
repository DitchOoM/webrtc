package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.TransportAddress

/** A TURN server (RFC 8656) and the long-term credential for it. */
@InternalIceApi
public class TurnServer(
    public val address: TransportAddress,
    public val username: String,
    public val password: String,
)

/** Which of its addresses a session lets the peer learn. */
public sealed interface CandidateOffer {
    /** Host, server-reflexive and relayed candidates. */
    public data object All : CandidateOffer

    /**
     * Relayed candidates only (the W3C's `iceTransportPolicy` "relay"): the peer never learns an address of this host. No end is
     * opened that could speak to the peer, no server-reflexive address is asked for, and a relayed candidate is signalled without the
     * local address behind it. Without a TURN server there is nothing to offer.
     */
    public data object RelayedOnly : CandidateOffer
}

/**
 * What to gather for one ICE generation: an end on each of [hosts] (port 0 lets the system choose), a server-reflexive address for
 * each from [stunServers], where every one of its family is asked and the first that saw another address is believed, and a relay for each
 * from every one of [turnServers] of its family. [offer] says how much of that the peer may learn; with [CandidateOffer.RelayedOnly] the [hosts] are only where the relays are reached from.
 *
 * What is in the plan is carried out at once. Servers whose addresses have to be looked up first come [later], and nothing waits for them but themselves.
 * What becomes of an address that this host gets afterwards is in [newAddresses]. The [interfaces] say which network each of the [hosts] is on, as far as
 * whoever makes the plan has read them ([AddressNetwork]).
 */
@InternalIceApi
public class GatherPlan(
    public val hosts: List<TransportAddress>,
    public val stunServers: List<TransportAddress> = emptyList(),
    public val turnServers: List<TurnServer> = emptyList(),
    public val offer: CandidateOffer = CandidateOffer.All,
    public val later: LaterServers = LaterServers.None,
    public val newAddresses: NewAddresses = NewAddresses.ByRestart,
    public val interfaces: List<LocalInterface> = emptyList(),
)

/** What an address is for that this host gets after a [GatherPlan] was made. */
@InternalIceApi
public sealed interface NewAddresses {
    /** Nothing: the ends are where the plan has them and nowhere else, as for a socket the application has bound. */
    @InternalIceApi
    public data object NotUsed : NewAddresses

    /** Something that the policy is asked about in the plan for an ICE restart, and only there. */
    @InternalIceApi
    public data object ByRestart : NewAddresses

    /**
     * It gets an end on [port] (0 lets the system choose) and asks the plan's servers from there: in the generation the plan is for while that may still
     * tell the peer candidates (RFC 8838 section 13), and by an ICE restart after that. One that [isWanted] says no to is not used.
     */
    @InternalIceApi
    public class GetAnEnd(
        public val port: UShort = 0u,
        public val isWanted: (IpAddress) -> Boolean = { true },
    ) : NewAddresses
}

/** Servers a [GatherPlan] cannot name yet. */
@InternalIceApi
public sealed interface LaterServers {
    @InternalIceApi
    public data object None : LaterServers

    /** [find] hands over each server when its address is known, from any thread, and returns when there are no more. */
    @InternalIceApi
    public class LookedUp(
        public val find: suspend (found: (FoundServer) -> Unit) -> Unit,
    ) : LaterServers
}

/** A server that was looked up. */
@InternalIceApi
public sealed interface FoundServer {
    @InternalIceApi
    public class Stun(
        public val address: TransportAddress,
    ) : FoundServer

    @InternalIceApi
    public class Turn(
        public val server: TurnServer,
    ) : FoundServer
}

/**
 * Decides what a session gathers. Asked once per ICE generation: when negotiation starts and again at every ICE restart (RFC 8445
 * section 9), which exists because the interfaces may have moved. The ends of the outgoing generation stay open until the new one
 * nominates, so a plan names a fresh port each time, or port 0.
 */
@InternalIceApi
public fun interface IceGatheringPolicy {
    public suspend fun plan(): GatherPlan
}

/** Why no server-reflexive address was learned on an end. */
public sealed interface ReflexiveFailure {
    /** No answer after every retransmission. */
    public data object NoResponse : ReflexiveFailure

    /** The server answered with [error]. */
    public class Rejected(
        public val error: StunErrorCode,
    ) : ReflexiveFailure {
        override fun toString(): String = "Rejected(${error.code} ${error.reason})"
    }

    /** The answer names no mapped address. */
    public data object MalformedResponse : ReflexiveFailure

    /** The network refuses the request for good: it is larger than the end can ever send ([why]). */
    public class Refused(
        public val why: NetworkRefusal,
    ) : ReflexiveFailure {
        override fun toString(): String = "Refused($why)"
    }

    /** The end was lost first. */
    public data object EndLost : ReflexiveFailure
}

/** Something gathering did not get. None of them ends anything; each explains a candidate that is missing. */
public sealed interface IceGatheringNotice {
    /** A server URL that cannot be used. */
    public class ServerUrlRejected(
        public val url: String,
        public val reason: IceServerUrlRejection,
    ) : IceGatheringNotice {
        override fun toString(): String = "ServerUrlRejected($url, $reason)"
    }

    /** The server's name did not resolve to an address. */
    public class ServerUnresolved(
        public val url: String,
    ) : IceGatheringNotice {
        override fun toString(): String = "ServerUnresolved($url)"
    }

    /** A `turn:` URL without a credential: a relay always needs one. */
    public class ServerCredentialMissing(
        public val url: String,
    ) : IceGatheringNotice {
        override fun toString(): String = "ServerCredentialMissing($url)"
    }

    /** The host's addresses could not be read, so there is nothing to open an end at. */
    public class InterfacesUnavailable(
        public val reason: InterfaceEnumerationFailure,
    ) : IceGatheringNotice {
        override fun toString(): String = "InterfacesUnavailable($reason)"
    }

    /** No end could be opened at [address], also after five seconds where the system says that it does not have the address: it may list one before it can be used. */
    public class AddressUnusable(
        public val address: TransportAddress,
        public val why: NetworkRefusal,
    ) : IceGatheringNotice {
        override fun toString(): String = "AddressUnusable($address, $why)"
    }

    /** The end [local] learned no server-reflexive address from [server]. */
    public class ReflexiveUnavailable(
        public val local: TransportAddress,
        public val server: TransportAddress,
        public val why: ReflexiveFailure,
    ) : IceGatheringNotice {
        override fun toString(): String = "ReflexiveUnavailable($local from $server, $why)"
    }

    /** The end [local] got no relay from [server], or lost the one it had. */
    public class RelayUnavailable(
        public val local: TransportAddress,
        public val server: TransportAddress,
        public val why: TurnFailure,
    ) : IceGatheringNotice {
        override fun toString(): String = "RelayUnavailable($local from $server, $why)"
    }

    /** Names were asked for and [address] could not be given one, so its host candidate was left out ([why] says what failed). */
    public class HostNameUnavailable(
        public val address: TransportAddress,
        public val why: MdnsDeclineReason,
    ) : IceGatheringNotice {
        override fun toString(): String = "HostNameUnavailable($address, $why)"
    }
}

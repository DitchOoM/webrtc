package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.IceDataPath
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.InterfaceEnumerationFailure
import com.ditchoom.webrtc.ice.MdnsDoubt
import com.ditchoom.webrtc.ice.MdnsHostName
import com.ditchoom.webrtc.ice.MdnsUnresolvedReason
import com.ditchoom.webrtc.ice.NetworkRefusal
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.TransportAddress

/**
 * Something a session decided that a caller cannot otherwise see — **non-fatal by construction**
 * (webrtc#106).
 *
 * **Why this is not a [PeerConnectionState].** Every case here leaves the session genuinely working. A
 * watcher that stopped, a candidate refused, an interface table that could not be read: in all three the
 * session is still `Connected` and still carrying data. Folding them into the lifecycle would make
 * "connected" mean two things, which is exactly the boolean-plus-nullable soup the state model exists to
 * forbid. They are *observations*, so they ride their own flow.
 *
 * **Why a flow at all, rather than logging.** Each of these was already computed, typed, and then
 * dropped on the floor because there was nowhere to put it. A
 * consumer that wants none of it collects nothing and pays nothing.
 *
 * **The discriminant is the variant.** Where a case carries a payload it is an already-typed reason
 * ([CandidateDiscardReason], [InterfaceEnumerationFailure]) — never a string, per standing directive 3.
 * The single exception is [NetworkWatcherStopped.cause], and it is deliberate: that `Throwable` crosses
 * an API boundary from a [NetworkMonitor][com.ditchoom.webrtc.ice.NetworkMonitor] the **app** supplied,
 * so its type is the app's to know and ours to pass through intact. Branch on the variant; read the
 * `cause` to diagnose, never to decide.
 *
 * Delivery is **lossy on purpose** — see [PeerConnection.diagnostics]. A diagnostic channel that can
 * stall the session it describes is worse than no diagnostic channel.
 */
public sealed interface SessionDiagnostic {
    /** [count] diagnostics were dropped before the next one, because this reader was too far behind. Another reader may have them. */
    public class Missed(
        public val count: Long,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean = other is Missed && other.count == count

        override fun hashCode(): Int = count.hashCode()

        override fun toString(): String = "Missed($count)"
    }

    /**
     * [IceRestartPolicy.OnNetworkChange] is no longer armed: collecting the app's
     * [NetworkMonitor][com.ditchoom.webrtc.ice.NetworkMonitor] raised, so the session has fallen back to
     * exactly what [IceRestartPolicy.Manual] would have given it.
     *
     * **The session is fine and stays fine** — that is the whole design, and it was not free. Before the
     * guard existed this throw escaped into the app's own `CoroutineScope` and cancelled everything it
     * held, so a one-line Android manifest mistake (`ACCESS_NETWORK_STATE` stripped, socket raising
     * `NetworkMonitorPermissionException`) killed a healthy data channel. What the guard could not do is
     * *say* so, which is why this variant exists: an app that opted into automatic restart and silently
     * stopped getting it had no way to find out short of registering a second collector on a monitor the
     * session already holds.
     *
     * Not retried, and there is no backoff worth writing: the causes are permanent by nature — a missing
     * install-time permission, a platform API that is simply absent. Fix the cause and build a new
     * session.
     */
    public class NetworkWatcherStopped(
        /** What collection raised. Diagnostic payload — never a discriminant; see the type KDoc. */
        public val cause: Throwable,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean = other is NetworkWatcherStopped && other.cause == cause

        override fun hashCode(): Int = cause.hashCode()

        override fun toString(): String = "NetworkWatcherStopped(cause=$cause)"
    }

    /**
     * The [NetworkMonitor][com.ditchoom.webrtc.ice.NetworkMonitor] of [IceRestartPolicy.OnNetworkChange] tells which addresses there are and no more. The
     * session does not hear from it that the system sends by another network, so a phone that is back on its Wi-Fi moves there only when mobile has ended
     * or is silent, and not while mobile still works.
     *
     * What to do: pass the monitor of `systemNetworkMonitor()` itself. One that wraps it, also by delegation, tells addresses only, whatever is in it.
     * Where the monitor has to be your own, nothing is wrong with the session, and this can be ignored.
     *
     * Told once for each connection.
     */
    public data object NetworkMonitorTellsAddressesOnly : SessionDiagnostic

    /**
     * A trickled remote candidate was deliberately not added to the checklist (RFC 8838 §3.1).
     *
     * Worth surfacing because "the candidate never arrived", "the candidate was malformed" and "the
     * candidate named a generation we have left" present identically — connectivity that should have
     * worked and did not — and only [reason] tells them apart. Routine during an ICE restart: a peer that
     * trickles candidates for the outgoing generation while the new one is being signaled produces these
     * by design, and they are not a fault.
     */
    public class RemoteCandidateDiscarded(
        /** The `candidate:` line as signaled, verbatim, so it can be matched against the wire. */
        public val candidate: String,
        /** Why the core refused it — exhaustively matchable. */
        public val reason: CandidateDiscardReason,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean =
            other is RemoteCandidateDiscarded &&
                other.candidate == candidate &&
                other.reason == reason

        override fun hashCode(): Int = listOf(candidate, reason).hashCode()

        override fun toString(): String = "RemoteCandidateDiscarded(candidate=$candidate, reason=$reason)"
    }

    /**
     * The OS interface table could not be read, so automatic restart is running on a **stale** view of
     * the local addresses.
     *
     * Deliberately not treated as "every interface went away": that input is precisely what
     * `pathRidesOneOf` reads as *"the interface carrying our selected pair is gone"*, so reporting a
     * failed probe as an empty set would restart a healthy session on every signal. The last good set
     * stands instead — correct, and invisible, which is what this reports. A single occurrence is
     * usually transient; a persistent one means automatic restart is effectively disarmed while still
     * appearing armed.
     */
    public class InterfaceProbeFailed(
        /** Why the enumeration failed — `NoPlatformApi` is permanent, `EnumerationFailed` may not be. */
        public val reason: InterfaceEnumerationFailure,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean = other is InterfaceProbeFailed && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "InterfaceProbeFailed(reason=$reason)"
    }

    /**
     * The **local socket** refused an outgoing ICE datagram — a connectivity check, a nomination, a
     * keep-alive, or relayed data.
     *
     * Non-fatal, and deliberately so: ICE is built to survive lost datagrams, so a refused transmit is
     * dropped and retransmitted exactly as a dropped one would be, and if the path is genuinely dead the
     * establishment and RFC 7675 consent backstops still reach a typed terminal on their own schedule.
     * The session is not in a distinct state and is not being lied to.
     *
     * **What this exists to make visible is the silent case.** Without it, a socket refusing every send
     * presents identically to a peer that stopped answering — the session ends at
     * `IceFailureReason.NoCandidatePairs` or `.ConsentExpired`, both of which name the symptom and point
     * outward, while the cause was local and already known inside the driver. A run of these against a
     * checklist that otherwise looks healthy is the tell, and it is not recoverable from any other
     * surface.
     *
     * A single occurrence is usually transient. A sustained stream means the local send path is broken —
     * a closed or unbound socket, a payload past the interface MTU, a route that went away.
     */
    public class TransmitFailed(
        /** What the network answered. */
        public val why: NetworkRefusal,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean = other is TransmitFailed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "TransmitFailed(why=$why)"
    }

    /** Gathering did not get a candidate it was asked for. The others stand. */
    public class CandidateUnavailable(
        public val notice: IceGatheringNotice,
    ) : SessionDiagnostic {
        override fun toString(): String = "CandidateUnavailable($notice)"
    }

    /**
     * The gathering policy threw instead of answering with a plan. This ICE generation has no candidates of ours, and ends with
     * [com.ditchoom.webrtc.ice.IceFailureReason.NoLocalCandidates].
     */
    public class GatheringFailed(
        public val cause: Throwable,
    ) : SessionDiagnostic {
        override fun toString(): String = "GatheringFailed($cause)"
    }

    /**
     * The peer's offer met our own, which had no answer yet (glare), and ours was rolled back in favour of it, as a browser does. What our
     * offer wanted is still to be had: [PeerConnection.negotiationNeeded] says when.
     */
    public data object LocalOfferRolledBack : SessionDiagnostic

    /**
     * The peer hid an address behind [name], as browsers do, and there is no address to be had for it, for [reason]. That candidate is not used, and
     * nothing waited for it. [MdnsUnresolvedReason.NoAnswer] on a phone is most often the permission for multicast (see [HostNames]).
     */
    public class NameUnresolved(
        public val name: MdnsHostName,
        public val reason: MdnsUnresolvedReason,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean = other is NameUnresolved && other.name == name && other.reason == reason

        override fun hashCode(): Int = name.hashCode() * 31 + reason.hashCode()

        override fun toString(): String = "NameUnresolved($name, $reason)"
    }

    /** The application's resolver threw instead of answering for [name], so the peer's candidate of that name is not used. */
    public class NameLookupFailed(
        public val name: MdnsHostName,
        public val cause: Throwable,
    ) : SessionDiagnostic {
        override fun toString(): String = "NameLookupFailed($name, $cause)"
    }

    /**
     * The application's advertiser threw instead of naming [address]. The candidate is left out, and its address is not told in place of
     * the name.
     */
    public class NameAdvertisingFailed(
        public val address: TransportAddress,
        public val cause: Throwable,
    ) : SessionDiagnostic {
        override fun toString(): String = "NameAdvertisingFailed($address, $cause)"
    }

    /**
     * The peer was told [name] in place of [address], and it will likely find nothing behind it, for [doubt]. Without another way, such as a
     * server-reflexive or relayed candidate, there will be no direct connection. The address itself is not told instead: that is the
     * application's to decide, with [HostNames.ResolvedOnly].
     */
    public class HostNameDoubtful(
        public val address: TransportAddress,
        public val name: MdnsHostName,
        public val doubt: MdnsDoubt,
    ) : SessionDiagnostic {
        override fun toString(): String = "HostNameDoubtful($address as $name, $doubt)"
    }

    /** Something inside threw where the session could go on without it, such as one step of closing it. The other steps were taken. */
    public class InternalFailure(
        public val cause: Throwable,
    ) : SessionDiagnostic {
        override fun toString(): String = "InternalFailure($cause)"
    }

    /**
     * The local end [base] is gone: its socket closed under the session, or a TURN server gave its relay up. If the pair in use
     * stood on it and no other one was agreed on, the connection is [PeerConnectionState.Lost] at once, with
     * [com.ditchoom.webrtc.ice.IceFailureReason.LocalEndLost].
     */
    public class LocalEndLost(
        public val base: TransportAddress,
    ) : SessionDiagnostic {
        override fun toString(): String = "LocalEndLost($base)"
    }

    /**
     * A **TURN server refused a permission** (RFC 8656 §9), so that relay allocation will not carry
     * traffic to that peer.
     *
     * Non-fatal for the same reason the rest of this type is: a permission is per-peer and a session
     * normally has several pairs, so one refusal leaves the others working. Where it is *not* survivable —
     * a relay-only session, or a peer behind a symmetric NAT where the relay is the only path — the
     * existing ICE terminals still fire on their own schedule; this is what makes them explicable rather
     * than what reports them.
     *
     * **The silent case it exists to end.** A refused permission and a peer that never answered present
     * identically: checks go out, nothing comes back, and the session ends at
     * `IceFailureReason.NoCandidatePairs` — a symptom that points at the network while the server had
     * already said, in as many words, that it would not relay this. That cost a dual-stack `relay-only`
     * lane a full investigation whose only evidence was a packet capture, twice.
     *
     * The refusal that matters most is **443 Peer Address Family Mismatch** (RFC 6156 §9.1) and it is
     * reachable without any client fault: a server that reports an allocation at an address of the wrong
     * family hands out a relay candidate whose own permissions it then refuses. **403 Forbidden** is the
     * other — a policy or quota decision, and permanent for that peer.
     */
    public class RelayPermissionRefused(
        /** Which allocation refused — its relayed address; a dual-stack session holds more than one. */
        public val relay: TransportAddress,
        /** The peer the permission was for. */
        public val peer: TransportAddress,
        /**
         * What the server answered. Unlike the `Throwable` payloads here this **is** a discriminant — it
         * is a protocol code, not a foreign type — so branch on [StunErrorCode.code]; the reason text is
         * the server's own and is diagnostic only.
         */
        public val error: StunErrorCode,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean =
            other is RelayPermissionRefused &&
                other.relay == relay &&
                other.peer == peer &&
                other.error == error

        override fun hashCode(): Int = listOf(relay, peer, error).hashCode()

        override fun toString(): String = "RelayPermissionRefused(relay=$relay, peer=$peer, error=$error)"
    }

    /**
     * Application data stopped riding one ICE path and started riding another — an RFC 8445 §9 restart
     * that nominated a genuinely different pair, most often a Wi-Fi→cellular walk or a carrier switch.
     * The SCTP association was told, and reset its congestion state, RTT estimate and retransmission
     * error budget accordingly (RFC 8261 §6.1).
     *
     * **Non-fatal, and in fact the opposite:** this is the session surviving something that would
     * otherwise have ended it. It is here rather than in [PeerConnectionState] because a migration is not
     * a state — the session is `Connected` before and after, and the transition is instantaneous — while
     * the throughput dip that follows a congestion reset is real and is otherwise unexplainable from
     * outside. Without it, a session that quietly halves its rate after a network change looks identical
     * to a session that met a congested link.
     *
     * **Emitted on a move, never on the first path.** Learning where data rides is not the path changing:
     * a first nomination produces no diagnostic, so a count of these over a session is a count of actual
     * migrations. Nor is it emitted when a restart merely *begins* — RFC 8445 §9 keeps data on the
     * retained pair for the whole restart window, so the event lands when the new pair nominates and not
     * one signal earlier.
     *
     * [IceDataPath] rather than [com.ditchoom.webrtc.ice.CandidatePair] is what both fields carry, and
     * that is what makes the count trustworthy: pair identity reports two moves that are not moves (a
     * restart re-gathering the same interface at a different ordinal, and a host pair superseded by a
     * server-reflexive one over the same socket), and each would otherwise appear here as a migration
     * that cost a healthy path its measurements. See that type.
     */
    public class DataPathMigrated(
        /** The transmit identity data was riding until now. */
        public val from: IceDataPath,
        /** The transmit identity it rides from now on. */
        public val to: IceDataPath,
    ) : SessionDiagnostic {
        override fun equals(other: Any?): Boolean = other is DataPathMigrated && other.from == from && other.to == to

        override fun hashCode(): Int = listOf(from, to).hashCode()

        override fun toString(): String = "DataPathMigrated(from=$from, to=$to)"
    }
}

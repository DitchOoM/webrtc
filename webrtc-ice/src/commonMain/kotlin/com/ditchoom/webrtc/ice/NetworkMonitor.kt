package com.ditchoom.webrtc.ice

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.NetworkKind
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.jvm.JvmInline

/** A network interface's identity, never a bare `String`. */
@JvmInline
public value class NetworkId(
    public val value: String,
)

/** An address of a local interface; its port says nothing. */
public class LocalInterface(
    public val networkId: NetworkId,
    public val address: TransportAddress,
) {
    override fun equals(other: Any?): Boolean = other is LocalInterface && other.networkId == networkId && other.address == address

    override fun hashCode(): Int = listOf(networkId, address).hashCode()

    override fun toString(): String = "LocalInterface(networkId=$networkId, address=$address)"
}

/** Which of this host's networks has an address. Two addresses are on the same way out when both are [Is] with the same [Is.id]. */
@InternalIceApi
public sealed interface AddressNetwork {
    /** Nobody says, or two networks have it. It is neither the network of another address nor a different one. */
    @InternalIceApi
    public data object NotKnown : AddressNetwork

    @InternalIceApi
    public data class Is(
        public val id: NetworkId,
    ) : AddressNetwork
}

/** The network of [address] where every interface is a network of its own, as on the JVM, Linux and Apple's systems. */
@InternalIceApi
public fun List<LocalInterface>.networkOf(address: IpAddress): AddressNetwork {
    var found: AddressNetwork = AddressNetwork.NotKnown
    for (has in this) {
        if (has.address.ip != address) continue
        val here = AddressNetwork.Is(has.networkId)
        if (found != AddressNetwork.NotKnown && found != here) return AddressNetwork.NotKnown
        found = here
    }
    return found
}

/**
 * Which addresses this host has, and when that changes. A change is a **hint**: it has the pair in use checked once more and may lead the
 * application to restart ICE. An address that was there and is gone takes the sockets on it along, but never the one in use or the last one, and it ends
 * no connection; only an unanswered consent check does (RFC 7675).
 */
public interface NetworkMonitor {
    /** The interfaces there are now. */
    public fun interfaces(): List<LocalInterface>

    /** Emits the new set whenever it changes. */
    public val changes: Flow<List<LocalInterface>>

    /** Emits when a reading failed. [changes] says nothing then: a failed reading is not an empty one. */
    public val probeFailures: Flow<InterfaceEnumerationFailure> get() = emptyFlow()
}

/** A [NetworkMonitor] that also hears of a network that is better with the addresses there were. An application's own monitor may not. */
@InternalIceApi
public interface NetworkImprovements {
    /**
     * Emits when the system has a network again or a better one, also when no address changed: mobile service that returns (Android), a network
     * found to lead to the internet. A **hint** like [NetworkMonitor.changes], and heard while those are collected.
     */
    public val improvements: Flow<Unit>
}

/** A [NetworkMonitor] that also hears which network the system sends by, when nobody asks for another. An application's own monitor may not. */
@InternalIceApi
public interface DefaultNetworks {
    /** Emits the default network there is and each change of it or of its addresses, in order. A **hint**, and heard while [NetworkMonitor.changes] are collected. */
    public val defaultNetwork: Flow<DefaultNetwork>
}

/** WebRTC goes around no VPN by itself. */
@InternalIceApi
public val WEBRTC_AROUND_VPN: AroundVpn = AroundVpn.Never

/** The network the system sends by, as far as it says. */
@InternalIceApi
public sealed interface DefaultNetwork {
    /** Nobody has said anything yet. */
    @InternalIceApi
    public data object Untold : DefaultNetwork

    /** There is none, or it leads nowhere for now. */
    @InternalIceApi
    public data object None : DefaultNetwork

    /** It is [id], which only says whether two are the same one. It may have no address yet: IPv6 comes later than IPv4 on many a Wi-Fi. */
    @InternalIceApi
    public data class Is(
        public val id: NetworkId,
        public val addresses: Set<IpAddress>,
        /** Whether it is a VPN, above all: nothing goes beside one, or beside what may be one. */
        public val kind: NetworkKind,
    ) : DefaultNetwork {
        /** Those a candidate can stand on. */
        public val gatherable: Set<IpAddress> get() = addresses.filterTo(LinkedHashSet()) { !it.isLoopback && !it.isLinkLocalV6 }

        /**
         * Whether a socket on [address] stands on it. The system does not name the IPv4 address that a network without IPv4 lends to its applications
         * (RFC 7335), so any network without one may be behind it.
         */
        public fun carries(address: IpAddress): Boolean = address in addresses || (address.isLent && addresses.none { it is IpAddress.V4 })
    }
}

/** 192.0.0.0/29 (RFC 7335). */
internal val IpAddress.isLent: Boolean get() = this is IpAddress.V4 && bits shr 3 == 0xC0000000u shr 3

/** Whether a candidate can stand on it: IPv6 link-local addresses mean nothing without their zone, and loopback reaches nobody. */
@InternalIceApi
public val LocalInterface.isGatherable: Boolean get() = !address.ip.isLoopback && !address.ip.isLinkLocalV6

internal val IpAddress.isLoopback: Boolean
    get() =
        when (this) {
            is IpAddress.V4 -> bits shr 24 == 127u
            is IpAddress.V6 -> hi == 0uL && lo == 1uL
        }

/** `fe80::/10` (RFC 4291 section 2.5.6). */
internal val IpAddress.isLinkLocalV6: Boolean
    get() = this is IpAddress.V6 && hi shr 54 == 0x3FAuL

/**
 * One reading of the OS interface table — **sealed**, because "I could not read it" is a distinct
 * outcome from "I read it and it is empty", and collapsing the two is not a cosmetic mistake here: an
 * empty interface set is precisely the input [IceAgent.standsOn] reads as *"the interface
 * carrying our selected pair is gone"*, so a failed probe reported as an empty list would restart ICE on
 * a perfectly healthy session, every time the platform signalled.
 */
@InternalIceApi
public sealed interface InterfaceSnapshot {
    /** The OS interface table, as read. May legitimately be empty (a host with every interface down). */
    @InternalIceApi
    public data class Enumerated(
        public val interfaces: List<LocalInterface>,
    ) : InterfaceSnapshot

    /** The table could not be read — see the exhaustive [reason]. Never an empty [Enumerated]. */
    @InternalIceApi
    public data class Unavailable(
        public val reason: InterfaceEnumerationFailure,
    ) : InterfaceSnapshot
}

/**
 * Why an interface enumeration produced nothing — a typed reason, exhaustively matchable. The
 * discriminant is the type; the strings inside are diagnostics only (standing directive 3).
 */
public sealed interface InterfaceEnumerationFailure {
    /**
     * This platform exposes **no** interface table at all, and never will: a browser page cannot see the
     * machine's NICs, by design. Distinct from [EnumerationFailed], which is a transient failure of an API
     * that does exist — a caller can meaningfully retry that one, and can only give up on this one.
     */
    public data object NoPlatformApi : InterfaceEnumerationFailure

    /**
     * The platform has an enumeration API and this call failed (a `getifaddrs` errno, a JVM
     * `SocketException`). [diagnostic] is prose for a log, never a discriminant — branch on the type.
     */
    public class EnumerationFailed(
        public val diagnostic: String,
    ) : InterfaceEnumerationFailure {
        override fun equals(other: Any?): Boolean = other is EnumerationFailed && other.diagnostic == diagnostic

        override fun hashCode(): Int = diagnostic.hashCode()

        override fun toString(): String = "EnumerationFailed(diagnostic=$diagnostic)"
    }
}

/**
 * Read the OS interface table **once**, synchronously — the *enumeration* half of a production
 * [NetworkMonitor].
 *
 * This is deliberately **not** delegated to `com.ditchoom:network-monitor`, and the reason is structural
 * rather than a preference: socket's `NetworkMonitor` answers *"is the network up, and what link am I
 * on"* — one sealed `NetworkState` on the link -> route -> internet ladder, carrying a `NetworkId` of
 * `Link(kind, handle)` / `KindOnly` / `Unidentified`, whose per-link discriminator is documented as a
 * numeric OS handle, "never an interface-name string". It carries **no addresses at all**. But [IceAgent.standsOn] compares the selected pair's
 * local **IP** against the interface set, so ICE needs an address list socket structurally cannot
 * provide. Socket supplies the *trigger* ([InterfaceChangeTrigger.Signalled]); this supplies the
 * addresses. The two halves are why this file exists alongside the dependency rather than instead of it.
 */
@InternalIceApi
public fun interface InterfaceEnumerator {
    /** Read the interface table now. Must not throw: a failure is an [InterfaceSnapshot.Unavailable]. */
    public fun enumerate(): InterfaceSnapshot
}

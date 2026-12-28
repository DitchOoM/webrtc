package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.isGatherable
import com.ditchoom.webrtc.stun.IpAddress

/**
 * What speaks for a restart. Two that are equal are one fact told twice: the first restart has had it already, so the second is worth a try only after a
 * pause ([RestartPolicy]).
 */
internal sealed interface RestartReason {
    /** Nothing comes over the pair in use, and the host has [addresses]. */
    data class Silence(
        val addresses: Set<IpAddress>,
    ) : RestartReason

    /** The host has [addresses], and what carries data stands on none of them or does not know of one. */
    data class Addresses(
        val addresses: Set<IpAddress>,
    ) : RestartReason

    /** The system has a network again or a better one, with [addresses]. */
    data class BetterNetwork(
        val addresses: Set<IpAddress>,
    ) : RestartReason

    /** A socket opens at [address] now. The restart that was asked for when the host got it came too early. */
    data class Opens(
        val address: IpAddress,
    ) : RestartReason

    /** The system sends by another network than the pair in use stands on. Each is a fact of its own: [MovePolicy] has its own pauses. */
    class Move : RestartReason
}

internal fun List<LocalInterface>.ips(): Set<IpAddress> = mapTo(LinkedHashSet()) { it.address.ip }

/** Those a candidate can stand on. */
internal fun List<LocalInterface>.usable(): Set<IpAddress> = filter { it.isGatherable }.ips()

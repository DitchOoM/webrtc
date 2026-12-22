package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidatePair
import com.ditchoom.webrtc.ice.DataCarrier
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceDataPath
import com.ditchoom.webrtc.ice.localSocket
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import com.ditchoom.webrtc.stun.IpAddress

// Fixed lower-layer framing, in the order a datagram wears it. File-private rather than a `const val` in
// a private companion, which is still emitted as a public static field.
private const val IPV4_HEADER_BYTES = 20
private const val IPV6_HEADER_BYTES = 40
private const val UDP_HEADER_BYTES = 8

// A DTLS 1.2 AES-GCM record: the 13-byte record header, the 8-byte explicit nonce, and the 16-byte tag
// (`Dtls12RecordProtection`). DTLS 1.3 is smaller — a 2-to-5-byte unified header, the tag, and one inner
// content-type byte — so 1.2 is the worst case and the one an overhead estimate has to survive. Sizing
// for the smaller of the two would put a datagram over the path MTU on every 1.2 session, which is the
// half of the negotiation this layer does not get to choose.
private const val DTLS12_RECORD_BYTES = 37

// A TURN Send indication (RFC 8656 §11.2), which is how `TurnAllocation.send` frames relayed application
// data: the 20-byte STUN header, an XOR-PEER-ADDRESS attribute, and the DATA attribute's own TLV header.
// The attribute value is 8 bytes for an IPv4 peer and 20 for an IPv6 one (RFC 8489 §14.1/§14.3).
private const val STUN_HEADER_BYTES = 20
private const val STUN_ATTRIBUTE_HEADER_BYTES = 4
private const val XOR_ADDRESS_V4_VALUE_BYTES = 8
private const val XOR_ADDRESS_V6_VALUE_BYTES = 20

/** What one look at where data rides showed. */
internal sealed interface PathObservation {
    /** No carrier, or the path it was on before. */
    data object Unchanged : PathObservation

    /** The first path of the session: learning where data goes is not a move. */
    data object Adopted : PathObservation

    data class Migrated(
        val from: IceDataPath,
        val to: IceDataPath,
    ) : PathObservation
}

/**
 * Tells a move of the session's data from a re-statement of where it is. It lives as long as the session, not as long as an ICE
 * generation, so the path before a restart is still known when the next one nominates.
 *
 * Compared by [IceDataPath], not by candidate pair: a restart that gathers the same interface again and a host pair replaced by a
 * server-reflexive one over the same socket change the pair and move nothing. No carrier is no move either; the last path stands.
 */
internal class DataPathFold {
    private sealed interface Riding {
        data object NotYet : Riding

        class On(
            val path: IceDataPath,
        ) : Riding
    }

    private var riding: Riding = Riding.NotYet

    fun observe(carrier: DataCarrier): PathObservation {
        val to = (carrier as? DataCarrier.Riding ?: return PathObservation.Unchanged).path
        val from = riding
        if (from is Riding.On && from.path == to) return PathObservation.Unchanged
        riding = Riding.On(to)
        return when (from) {
            Riding.NotYet -> PathObservation.Adopted
            is Riding.On -> PathObservation.Migrated(from.path, to)
        }
    }
}

/** What the association must know of [pair]'s route. */
internal fun pathShapeOf(pair: CandidatePair): SctpPathShape = SctpPathShape(familyOf(pair), overheadOf(pair))

/**
 * The address family whose MTU rules the path must obey.
 *
 * On a **direct** pair this is simply the family both ends share — RFC 8445 §6.1.2.2 pairs only
 * same-family candidates, so there is one answer. On a **relayed** pair there are two IP paths and they
 * need not agree: our socket reaches the TURN server over one family and the server reaches the peer over
 * another. A datagram has to survive both, so the more constrained wins, which for these two families
 * means IPv6 — the one whose routers refuse to fragment (RFC 8200 §5).
 */
private fun familyOf(pair: CandidatePair): PathAddressFamily {
    val ourLeg = familyOf(pair.local.localSocket.ip)
    val peerLeg = familyOf(pair.remote.address.ip)
    return if (ourLeg.unprobedPathMtu <= peerLeg.unprobedPathMtu) ourLeg else peerLeg
}

private fun familyOf(ip: IpAddress): PathAddressFamily =
    when (ip) {
        is IpAddress.V4 -> PathAddressFamily.Ipv4
        is IpAddress.V6 -> PathAddressFamily.Ipv6
    }

/**
 * Everything an SCTP packet on this pair pays below SCTP.
 *
 * The IP header is sized from `IceCandidate.localSocket` — the socket the datagram genuinely leaves the
 * host on — and **not** from the candidate's `base`. For a relayed candidate those differ: the base is an
 * address on the TURN server, which is not on any local link and whose family says nothing about the
 * header our own IP stack writes.
 *
 * A relayed pair then pays a TURN Send indication on top, sized from the **peer's** family because that
 * is what the XOR-PEER-ADDRESS attribute carries. The worst case this can produce is a relayed IPv6
 * session at 40 + 8 + 37 + 48 = 133 bytes, comfortably inside [PathOverheadBytes]'s 192-byte bound — the
 * bound that makes the derived fragment ceiling legal by construction rather than by clamping.
 */
private fun overheadOf(pair: CandidatePair): PathOverheadBytes {
    val ipHeader =
        when (pair.local.localSocket.ip) {
            is IpAddress.V4 -> IPV4_HEADER_BYTES
            is IpAddress.V6 -> IPV6_HEADER_BYTES
        }
    val relayFraming =
        when (pair.local) {
            is IceCandidate.Relayed -> sendIndicationBytes(pair.remote.address.ip)
            is IceCandidate.Host, is IceCandidate.ServerReflexive, is IceCandidate.PeerReflexive -> 0
        }
    return PathOverheadBytes(ipHeader + UDP_HEADER_BYTES + DTLS12_RECORD_BYTES + relayFraming)
}

private fun sendIndicationBytes(peer: IpAddress): Int {
    val xorPeerAddress =
        STUN_ATTRIBUTE_HEADER_BYTES +
            when (peer) {
                is IpAddress.V4 -> XOR_ADDRESS_V4_VALUE_BYTES
                is IpAddress.V6 -> XOR_ADDRESS_V6_VALUE_BYTES
            }
    return STUN_HEADER_BYTES + xorPeerAddress + STUN_ATTRIBUTE_HEADER_BYTES
}

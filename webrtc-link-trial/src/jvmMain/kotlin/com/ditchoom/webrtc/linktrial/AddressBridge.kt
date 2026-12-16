package com.ditchoom.webrtc.linktrial

import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress

// WANTED: PeerKey.of(family, port, networkOrderBytes) and PeerKey.ip(): both with a DEFINED byte order, because ICE
// compares an address it parsed out of SDP / XOR-MAPPED-ADDRESS with the source of a received datagram, and puts the
// source of a peer-reflexive candidate back into SDP text.
// HAD TO WRITE: this bridge. It only works because this trial owns both ends (the virtual link and this file agree on
// network order). PeerKey says "byte order unspecified on purpose ... only comparable with one made by the same decoder"
// and "never turned back into an address", so against a real engine this file cannot be written at all.
fun TransportAddress.toPeerKey(): PeerKey =
    when (val a = ip) {
        is IpAddress.V4 -> PeerKey.v4(port.toInt(), a.bits.toLong())
        is IpAddress.V6 -> PeerKey.v6(port.toInt(), a.hi.toLong(), a.lo.toLong())
    }

fun PeerKey.toTransportAddress(): TransportAddress =
    when (family) {
        PeerFamily.V4 -> TransportAddress(IpAddress.V4(lo.toUInt()), port.toUShort())
        PeerFamily.V6 -> TransportAddress(IpAddress.V6(hi.toULong(), lo.toULong()), port.toUShort())
        PeerFamily.Unknown -> error("a PeerKey with no address cannot become a TransportAddress")
    }

@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.webrtc

import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.udp.Cover
import com.ditchoom.udp.DatagramClaim
import com.ditchoom.udp.FirstBytes
import com.ditchoom.webrtc.ice.UdpSharedPort

/**
 * WebRTC's part of a UDP port that is shared (RFC 9443): the datagrams that begin with 0 to 3, which are STUN, and with 20 to 63, which are DTLS.
 *
 * ```
 * val shared = udp.share(scope) { claim(QuicClaim) to claim(WebRtcClaim) }.orReturn { return it }
 * val (quic, rtc) = shared.handles
 * webRtc(scope) { ownStack { sockets = WebRtcSockets.On(rtc) } }
 * ```
 *
 * Media would begin with 128 to 191, and this library has none, so those are left for whoever claims them. TURN's 64 to 79 are not among them either: a
 * connection asks a TURN server from a socket of its own, and QUIC can have all of its bytes on this port.
 */
@ExperimentalDatagramApi
public object WebRtcClaim : DatagramClaim<WebRtcPort> {
    override val name: String = "WebRTC"

    override val covers: List<Cover> = listOf(Cover(FirstBytes.matching { it in STUN || it in DTLS }))

    override fun handle(lane: AnyPeerDatagramChannel): WebRtcPort = WebRtcPort(UdpSharedPort(lane))

    override fun toString(): String = name
}

private val STUN = 0..3
private val DTLS = 20..63

@file:OptIn(ExperimentalHttpApi::class, ExperimentalIoApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.samples

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.use
import com.ditchoom.buffer.writeText
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Responded
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.server.Http3ServerExchange
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.retainAll
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.link.QuicClaim
import com.ditchoom.sansio.Fields
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.connectionScope
import com.ditchoom.udp.ShareLimits
import com.ditchoom.udp.bindUdp
import com.ditchoom.udp.share
import com.ditchoom.webrtc.Description
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.WebRtcClaim
import com.ditchoom.webrtc.WebRtcSockets
import com.ditchoom.webrtc.WebRtcSupport
import com.ditchoom.webrtc.webRtc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

// HTTP/3 and WebRTC on one UDP port. A client posts its offer to /offer over HTTP/3 and gets the answer, and then opens its data channels to the same port.

suspend fun serveOnePort(
    at: BindTo, // BindTo.anyAddress(Port(443))
    tls: QuicTlsConfig,
    onServing: (Port) -> Unit = {},
): Outcome<Unit, Failure> =
    connectionScope {
        val udp = bindUdp(at).orReturn { return@connectionScope Outcome.failed(it) }
        coroutineScope {
            // Clients that begin at the same time arrive in one burst, and what is more than waits here is lost: 64 by default. 1024 take 4 MB for each protocol.
            val room = (ShareLimits.Default.withInboxSlots(1024) as ShareLimits.Made.Ok).limits
            val port = udp.share(this, room) { claim(QuicClaim) to claim(WebRtcClaim) }
            val shared = port.orReturn { return@coroutineScope Outcome.failed(it) }
            val (quic, rtc) = shared.handles
            val webRtc =
                when (val support = webRtc(this) { ownStack { sockets = WebRtcSockets.On(rtc) } }) {
                    is WebRtcSupport.Available -> support.webRtc
                    is WebRtcSupport.Unavailable -> error("no WebRTC here: ${support.why}")
                }
            val served =
                bindQuic(Quiche, quic, Alpn(Http3Alpn), tls).fold(
                    { listener ->
                        onServing(listener.port)
                        listener.serve { serveHttp3(onRequest = { route(webRtc, this@coroutineScope) }) }
                        Outcome.ok(Unit)
                    },
                    { Outcome.failed(it) },
                )
            coroutineContext.cancelChildren() // the port's reader and the connections
            served
        }
    }

private suspend fun Http3ServerExchange.route(
    webRtc: WebRtc,
    connections: CoroutineScope,
): Responded {
    if (request.head.target.text != "/offer") return respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty))
    val sdp =
        request.body
            .retainAll(64.KiB)
            .getOrElse { return respond(ResponseHead(Status(400), HttpVersion.Http3, Fields.Empty)) }
            .use { it.contiguous() }
            .use { offer -> offer.readText(offer.remaining()) }
    val pc = webRtc.peerConnection().getOrElse { return respond(ResponseHead(Status(503), HttpVersion.Http3, Fields.Empty)) }
    val answer =
        answerTo(pc, Description.Offer(sdp)) ?: run {
            pc.close()
            return respond(ResponseHead(Status(400), HttpVersion.Http3, Fields.Empty)) // a client may send anything
        }
    connections.launch { serve(pc) }
    val body = BufferFactory.Default.allocate(answer.length.bytes)
    try {
        body.writeText(answer)
        body.resetForRead()
        return respond(ResponseHead(Status.Ok, HttpVersion.Http3, Fields.Empty), body)
    } finally {
        body.freeIfNeeded()
    }
}

private suspend fun serve(pc: PeerConnection) =
    try {
        coroutineScope { for (channel in pc.incomingDataChannels) launch { echo(channel) } }
    } finally {
        pc.close()
    }

/** The answer with all its candidates, at once: this side has its one port and asks nobody. It is null when the offer is of no use. */
private suspend fun answerTo(
    pc: PeerConnection,
    offer: Description.Offer,
): String? {
    pc.setRemoteDescription(offer).getOrElse { return null }
    return pc
        .setLocalDescriptionWithCandidates()
        .getOrElse { return null }
        .description.sdp
}

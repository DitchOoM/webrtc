package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.IceServer
import com.ditchoom.webrtc.ice.IceServerCredentials
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.SctpReliability
import com.ditchoom.webrtc.sctp.datachannel.ChannelIdentity
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import kotlinx.coroutines.suspendCancellableCoroutine
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import org.khronos.webgl.set
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds

private fun obj(): dynamic = js("({})")

private fun refusal(error: dynamic) =
    BrowserAnswer.Refused(error?.name.unsafeCast<String?>() ?: "Error", error?.message.unsafeCast<String?>().orEmpty())

/** Calls [action], whose errors are JavaScript's. */
private inline fun attempt(action: () -> Unit): BrowserAnswer =
    try {
        action()
        BrowserAnswer.Done()
    } catch (e: dynamic) {
        refusal(e)
    }

/** What the promise [call] makes comes to; [text] reads its value. */
private suspend fun promised(
    text: (dynamic) -> String = { "" },
    call: () -> dynamic,
): BrowserAnswer =
    suspendCancellableCoroutine { waiting ->
        val answer: (BrowserAnswer) -> Unit = { if (waiting.isActive) waiting.resume(it) }
        try {
            call().then({ value: dynamic -> answer(BrowserAnswer.Done(text(value))) }, { error: dynamic -> answer(refusal(error)) })
        } catch (e: dynamic) {
            answer(refusal(e))
        }
        Unit
    }

/** `RTCPeerConnection`, by hand. @throws BrowserRefusal when the browser does not make one of [iceServers]. */
internal class JsPeer(
    iceServers: List<IceServer>,
    candidates: CandidateOffer,
) : BrowserPeer {
    private val pc: dynamic = construct(iceServers, candidates)

    override val signalingState: String get() = pc.signalingState.unsafeCast<String>()

    override val sctpState: String get() =
        pc.sctp
            ?.state
            .unsafeCast<String?>()
            .orEmpty()

    override val maxMessageSize: Double get() = pc.sctp?.maxMessageSize.unsafeCast<Double?>() ?: 0.0

    override fun description(getter: String): BrowserText {
        val d = pc[getter]
        return if (d == null) BrowserText.None else BrowserText.Of(d.type.unsafeCast<String>(), d.sdp.unsafeCast<String>())
    }

    override fun listen(events: BrowserPeerEvents) {
        pc.onicecandidate = { event: dynamic ->
            val c = event.candidate
            if (c == null) {
                events.onGatheringComplete()
            } else {
                events.onIceCandidate(
                    line = c.candidate.unsafeCast<String>(),
                    mid = c.sdpMid.unsafeCast<String?>().orEmpty(),
                    index = c.sdpMLineIndex.unsafeCast<Int?>() ?: 0,
                    ufrag = c.usernameFragment.unsafeCast<String?>().orEmpty(),
                )
            }
        }
        pc.ondatachannel = { event: dynamic -> events.onDataChannel(JsChannel(event.channel)) }
        pc.onconnectionstatechange = { _: dynamic -> events.onConnectionState(pc.connectionState.unsafeCast<String>()) }
        pc.onsignalingstatechange = { _: dynamic -> events.onSignalingState() }
        pc.onnegotiationneeded = { _: dynamic -> events.onNegotiationNeeded() }
    }

    override suspend fun createOffer() = promised({ it.sdp.unsafeCast<String>() }) { pc.createOffer() }

    override suspend fun createAnswer() = promised({ it.sdp.unsafeCast<String>() }) { pc.createAnswer() }

    override suspend fun setLocalDescription() = promised { pc.setLocalDescription() }

    override suspend fun setLocalDescription(
        type: String,
        sdp: String,
    ) = promised { pc.setLocalDescription(description(type, sdp)) }

    override suspend fun setRemoteDescription(
        type: String,
        sdp: String,
    ) = promised { pc.setRemoteDescription(description(type, sdp)) }

    private fun description(
        type: String,
        sdp: String,
    ): dynamic {
        val d = obj()
        d.type = type
        if (sdp.isNotEmpty()) d.sdp = sdp
        return d
    }

    override suspend fun addIceCandidate(
        line: String,
        mid: String,
        index: Int,
        ufrag: String,
    ) = promised {
        val c = obj()
        c.candidate = line
        if (mid.isNotEmpty()) c.sdpMid = mid
        if (index >= 0) c.sdpMLineIndex = index
        if (ufrag.isNotEmpty()) c.usernameFragment = ufrag
        pc.addIceCandidate(c)
    }

    override fun createDataChannel(config: DataChannelConfig): BrowserChannel {
        val init = obj()
        init.ordered = config.delivery == DeliveryOrder.Ordered
        when (val r = config.reliability) {
            SctpReliability.Reliable -> Unit
            is SctpReliability.MaxRetransmits -> init.maxRetransmits = r.maxRetransmits
            is SctpReliability.MaxLifetime -> init.maxPacketLifeTime = r.maxLifetime.inWholeMilliseconds.toInt()
        }
        if (config.protocol.isNotEmpty()) init.protocol = config.protocol
        when (val identity = config.identity) {
            ChannelIdentity.InBand -> Unit
            is ChannelIdentity.Negotiated -> {
                init.negotiated = true
                init.id = identity.id.value.toInt()
            }
        }
        return try {
            JsChannel(pc.createDataChannel(config.label, init))
        } catch (e: dynamic) {
            throw BrowserRefusal(refusal(e))
        }
    }

    override fun restartIce() {
        pc.restartIce()
    }

    override fun close() {
        pc.close()
    }

    private fun construct(
        iceServers: List<IceServer>,
        candidates: CandidateOffer,
    ): dynamic {
        val config = obj()
        val servers = js("[]")
        for (server in iceServers) {
            val entry = obj()
            val urls = js("[]")
            for (u in server.urls) urls.push(u)
            entry.urls = urls
            when (val credentials = server.credentials) {
                IceServerCredentials.None -> Unit
                is IceServerCredentials.LongTerm -> {
                    entry.username = credentials.username
                    entry.credential = credentials.credential
                }
            }
            servers.push(entry)
        }
        config.iceServers = servers
        if (candidates == CandidateOffer.RelayedOnly) config.iceTransportPolicy = "relay"
        return try {
            js("new RTCPeerConnection(config)")
        } catch (e: dynamic) {
            throw BrowserRefusal(refusal(e))
        }
    }
}

private class JsChannel(
    private val dc: dynamic,
) : BrowserChannel {
    init {
        dc.binaryType = "arraybuffer"
    }

    override val config: DataChannelConfig
        get() {
            val retransmits = dc.maxRetransmits.unsafeCast<Int?>()
            val lifetime = dc.maxPacketLifeTime.unsafeCast<Int?>()
            return DataChannelConfig(
                label = dc.label.unsafeCast<String>(),
                protocol = dc.protocol.unsafeCast<String>(),
                delivery = if (dc.ordered.unsafeCast<Boolean>()) DeliveryOrder.Ordered else DeliveryOrder.Unordered,
                reliability =
                    when {
                        retransmits != null -> SctpReliability.MaxRetransmits(retransmits)
                        lifetime != null -> SctpReliability.MaxLifetime(lifetime.milliseconds)
                        else -> SctpReliability.Reliable
                    },
                identity = if (dc.negotiated.unsafeCast<Boolean>()) ChannelIdentity.Negotiated(StreamId(id)) else ChannelIdentity.InBand,
            )
        }

    override val id: Int get() = dc.id.unsafeCast<Int?>() ?: -1

    override val readyState: String get() = dc.readyState.unsafeCast<String>()

    override val bufferedAmount: Double get() = dc.bufferedAmount.unsafeCast<Double>()

    override fun tellWhenBufferedAmountIs(threshold: Double) {
        dc.bufferedAmountLowThreshold = threshold
    }

    override fun listen(events: BrowserChannelEvents) {
        dc.onopen = { _: dynamic -> events.onOpen() }
        dc.onbufferedamountlow = { _: dynamic -> events.onBufferedAmountLow() }
        dc.onclose = { _: dynamic -> events.onClose() }
        dc.onmessage = { event: dynamic ->
            val data = event.data
            events.onMessage(
                if (jsTypeOf(data) == "string") {
                    DataChannelPayload.Text(data.unsafeCast<String>())
                } else {
                    DataChannelPayload.Binary(bufferOf(data.unsafeCast<ArrayBuffer>()))
                },
            )
        }
    }

    override fun send(text: String) = attempt { dc.send(text) }

    override fun send(bytes: ReadBuffer) = attempt { dc.send(arrayOf(bytes)) }

    override fun close() {
        dc.close()
    }
}

private fun arrayOf(buf: ReadBuffer): ArrayBuffer {
    val start = buf.position()
    val len = buf.limit() - start
    val u8 = Uint8Array(len)
    for (i in 0 until len) u8[i] = buf.get(start + i)
    return u8.buffer
}

/** The memory is the browser's here and never an injected factory's: a page's session has no buffers of ours. */
private fun bufferOf(ab: ArrayBuffer): ReadBuffer {
    val u8 = Uint8Array(ab)
    val len = u8.length
    val out = BufferFactory.Default.allocate(maxOf(1, len).bytes, ByteOrder.BIG_ENDIAN)
    for (i in 0 until len) out.writeByte(u8[i])
    out.resetForRead()
    out.setLimit(len)
    return out
}

@file:OptIn(ExperimentalWasmJsInterop::class)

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
import kotlin.coroutines.resume
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.toJsString
import kotlin.time.Duration.Companion.milliseconds

// The same thin handles as the js target's `JsPeer`, through wasm's interop: opaque handles, `@JsFun` bridges and `JsString`. A JavaScript
// error is caught in JavaScript and crosses as its name and its message, because wasm sees neither. Binary messages cross as lowercase hex.

private suspend fun promised(call: ((JsString) -> Unit, (JsString, JsString) -> Unit) -> Unit): BrowserAnswer =
    suspendCancellableCoroutine { waiting ->
        val answer: (BrowserAnswer) -> Unit = { if (waiting.isActive) waiting.resume(it) }
        call(
            { text -> answer(BrowserAnswer.Done(text.toString())) },
            { name, message -> answer(BrowserAnswer.Refused(name.toString(), message.toString())) },
        )
    }

/** Of a bridge that gives back an empty string, or an error's name, a line feed and its message. */
private fun answerOf(outcome: JsString): BrowserAnswer {
    val text = outcome.toString()
    return if (text.isEmpty()) BrowserAnswer.Done() else BrowserAnswer.Refused(text.substringBefore('\n'), text.substringAfter('\n'))
}

/** `RTCPeerConnection`, by hand. @throws BrowserRefusal when the browser does not make one of [iceServers]. */
internal class WasmPeer(
    iceServers: List<IceServer>,
    candidates: CandidateOffer,
) : BrowserPeer {
    private val pc: JsRtcPeerConnection = construct(iceServers, candidates)

    override val signalingState: String get() = jsSignalingState(pc).toString()

    override val sctpState: String get() = jsSctpState(pc).toString()

    override val maxMessageSize: Double get() = jsMaxMessageSize(pc)

    override fun description(getter: String): BrowserText {
        val type = jsDescriptionType(pc, getter.toJsString()).toString()
        return if (type.isEmpty()) BrowserText.None else BrowserText.Of(type, jsDescriptionSdp(pc, getter.toJsString()).toString())
    }

    override fun listen(events: BrowserPeerEvents) {
        jsOnIceCandidate(
            pc,
            { line, mid, index, ufrag -> events.onIceCandidate(line.toString(), mid.toString(), index, ufrag.toString()) },
            { events.onGatheringComplete() },
        )
        jsOnDataChannel(pc) { events.onDataChannel(WasmChannel(it)) }
        jsOnConnectionStateChange(pc) { events.onConnectionState(it.toString()) }
        jsOnSignalingStateChange(pc) { events.onSignalingState() }
        jsOnNegotiationNeeded(pc) { events.onNegotiationNeeded() }
    }

    override suspend fun createOffer() = promised { done, refused -> jsCreateOffer(pc, done, refused) }

    override suspend fun createAnswer() = promised { done, refused -> jsCreateAnswer(pc, done, refused) }

    override suspend fun setLocalDescription() = promised { done, refused -> jsSetLocalByState(pc, done, refused) }

    override suspend fun setLocalDescription(
        type: String,
        sdp: String,
    ) = promised { done, refused -> jsSetLocal(pc, type.toJsString(), sdp.toJsString(), done, refused) }

    override suspend fun setRemoteDescription(
        type: String,
        sdp: String,
    ) = promised { done, refused -> jsSetRemote(pc, type.toJsString(), sdp.toJsString(), done, refused) }

    override suspend fun addIceCandidate(
        line: String,
        mid: String,
        index: Int,
        ufrag: String,
    ) = promised { done, refused ->
        jsAddIceCandidate(pc, line.toJsString(), mid.toJsString(), index, ufrag.toJsString(), done, refused)
    }

    override fun createDataChannel(config: DataChannelConfig): BrowserChannel {
        var why = BrowserAnswer.Refused("Error", "")
        val channel =
            jsCreateDataChannel(pc, config.label.toJsString(), initJson(config).toJsString()) { name, message ->
                why = BrowserAnswer.Refused(name.toString(), message.toString())
            }
        return WasmChannel(channel ?: throw BrowserRefusal(why))
    }

    override fun restartIce() = jsRestartIce(pc)

    override fun close() = jsClosePeer(pc)

    private fun construct(
        iceServers: List<IceServer>,
        candidates: CandidateOffer,
    ): JsRtcPeerConnection {
        var why = BrowserAnswer.Refused("Error", "")
        val made =
            jsNewPeer(configJson(iceServers, candidates).toJsString()) { name, message ->
                why = BrowserAnswer.Refused(name.toString(), message.toString())
            }
        return made ?: throw BrowserRefusal(why)
    }
}

private class WasmChannel(
    private val dc: JsRtcDataChannel,
) : BrowserChannel {
    init {
        jsSetArrayBuffer(dc)
    }

    override val config: DataChannelConfig
        get() {
            val retransmits = jsMaxRetransmits(dc)
            val lifetime = jsMaxPacketLifeTime(dc)
            return DataChannelConfig(
                label = jsLabel(dc).toString(),
                protocol = jsProtocol(dc).toString(),
                delivery = if (jsOrdered(dc)) DeliveryOrder.Ordered else DeliveryOrder.Unordered,
                reliability =
                    when {
                        retransmits >= 0 -> SctpReliability.MaxRetransmits(retransmits)
                        lifetime >= 0 -> SctpReliability.MaxLifetime(lifetime.milliseconds)
                        else -> SctpReliability.Reliable
                    },
                identity = if (jsNegotiated(dc)) ChannelIdentity.Negotiated(StreamId(id)) else ChannelIdentity.InBand,
            )
        }

    override val id: Int get() = jsId(dc)

    override val readyState: String get() = jsReadyState(dc).toString()

    override val bufferedAmount: Double get() = jsBufferedAmount(dc)

    override fun tellWhenBufferedAmountIs(threshold: Double) = jsSetLowThreshold(dc, threshold)

    override fun listen(events: BrowserChannelEvents) =
        jsListen(
            dc,
            open = { events.onOpen() },
            text = { events.onMessage(DataChannelPayload.Text(it.toString())) },
            binary = { events.onMessage(DataChannelPayload.Binary(hexToReadBuffer(it.toString()))) },
            low = { events.onBufferedAmountLow() },
            close = { events.onClose() },
        )

    override fun send(text: String) = answerOf(jsSendText(dc, text.toJsString()))

    override fun send(bytes: ReadBuffer) = answerOf(jsSendHex(dc, readBufferToHex(bytes).toJsString()))

    override fun close() = jsCloseChannel(dc)
}

// RTCConfiguration { iceServers: [{ urls, username?, credential? }] } as JSON (parsed in the bridge).
private fun configJson(
    iceServers: List<IceServer>,
    candidates: CandidateOffer,
): String =
    buildString {
        append('{')
        if (candidates == CandidateOffer.RelayedOnly) append("\"iceTransportPolicy\":\"relay\",")
        append("\"iceServers\":[")
        iceServers.forEachIndexed { i, server ->
            if (i > 0) append(',')
            append("{\"urls\":[")
            server.urls.forEachIndexed { j, url ->
                if (j > 0) append(',')
                append('"').append(jsonEscape(url)).append('"')
            }
            append(']')
            // Both halves together or neither (see the sealed IceServerCredentials).
            when (val credentials = server.credentials) {
                IceServerCredentials.None -> Unit
                is IceServerCredentials.LongTerm -> {
                    append(",\"username\":\"").append(jsonEscape(credentials.username)).append('"')
                    append(",\"credential\":\"").append(jsonEscape(credentials.credential)).append('"')
                }
            }
            append('}')
        }
        append("]}")
    }

private fun initJson(config: DataChannelConfig): String =
    buildString {
        append("{\"ordered\":").append(config.delivery == DeliveryOrder.Ordered)
        when (val r = config.reliability) {
            SctpReliability.Reliable -> Unit
            is SctpReliability.MaxRetransmits -> append(",\"maxRetransmits\":").append(r.maxRetransmits)
            is SctpReliability.MaxLifetime -> append(",\"maxPacketLifeTime\":").append(r.maxLifetime.inWholeMilliseconds.toInt())
        }
        if (config.protocol.isNotEmpty()) append(",\"protocol\":\"").append(jsonEscape(config.protocol)).append("\"")
        when (val identity = config.identity) {
            ChannelIdentity.InBand -> Unit
            is ChannelIdentity.Negotiated -> append(",\"negotiated\":true,\"id\":").append(identity.id.value.toInt())
        }
        append('}')
    }

private fun jsonEscape(s: String): String =
    buildString {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                else -> append(c)
            }
        }
    }

private const val HEX = "0123456789abcdef"

private fun readBufferToHex(buf: ReadBuffer): String {
    val start = buf.position()
    val end = buf.limit()
    val sb = StringBuilder((end - start) * 2)
    for (i in start until end) {
        val b = buf.get(i).toInt() and 0xFF
        sb.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
    }
    return sb.toString()
}

private fun hexDigit(c: Char): Int =
    when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> 0
    }

private fun hexToReadBuffer(hex: String): ReadBuffer {
    val len = hex.length / 2
    val out = BufferFactory.Default.allocate(maxOf(1, len).bytes, ByteOrder.BIG_ENDIAN)
    var i = 0
    while (i < len) {
        val hi = hexDigit(hex[i * 2])
        val lo = hexDigit(hex[i * 2 + 1])
        out.writeByte(((hi shl 4) or lo).toByte())
        i++
    }
    out.resetForRead()
    out.setLimit(len)
    return out
}

private external interface JsRtcPeerConnection : JsAny

private external interface JsRtcDataChannel : JsAny

@JsFun("() => (typeof RTCPeerConnection !== 'undefined')")
internal external fun jsRtcPeerConnectionAvailable(): Boolean

@JsFun("(cfg, no) => { try { return new RTCPeerConnection(JSON.parse(cfg)); } catch (e) { no(e.name, e.message); return null; } }")
private external fun jsNewPeer(
    cfgJson: JsString,
    refused: (JsString, JsString) -> Unit,
): JsRtcPeerConnection?

@JsFun(
    "(pc, cb, end) => { pc.onicecandidate = (e) => { const c = e.candidate; " +
        "if (c) cb(c.candidate, c.sdpMid || '', c.sdpMLineIndex || 0, c.usernameFragment || ''); else end(); }; }",
)
private external fun jsOnIceCandidate(
    pc: JsRtcPeerConnection,
    cb: (JsString, JsString, Int, JsString) -> Unit,
    complete: () -> Unit,
)

@JsFun("(pc, cb) => { pc.ondatachannel = (e) => cb(e.channel); }")
private external fun jsOnDataChannel(
    pc: JsRtcPeerConnection,
    cb: (JsRtcDataChannel) -> Unit,
)

@JsFun("(pc, cb) => { pc.onconnectionstatechange = () => cb(pc.connectionState); }")
private external fun jsOnConnectionStateChange(
    pc: JsRtcPeerConnection,
    cb: (JsString) -> Unit,
)

@JsFun("(pc, cb) => { pc.onsignalingstatechange = () => cb(); }")
private external fun jsOnSignalingStateChange(
    pc: JsRtcPeerConnection,
    cb: () -> Unit,
)

@JsFun("(pc, cb) => { pc.onnegotiationneeded = () => cb(); }")
private external fun jsOnNegotiationNeeded(
    pc: JsRtcPeerConnection,
    cb: () -> Unit,
)

@JsFun("(pc) => pc.signalingState")
private external fun jsSignalingState(pc: JsRtcPeerConnection): JsString

@JsFun("(pc) => (pc.sctp ? pc.sctp.state : '')")
private external fun jsSctpState(pc: JsRtcPeerConnection): JsString

@JsFun("(pc) => (pc.sctp && pc.sctp.maxMessageSize != null ? pc.sctp.maxMessageSize : 0)")
private external fun jsMaxMessageSize(pc: JsRtcPeerConnection): Double

@JsFun("(pc, getter) => pc[getter] ? pc[getter].type : ''")
private external fun jsDescriptionType(
    pc: JsRtcPeerConnection,
    getter: JsString,
): JsString

@JsFun("(pc, getter) => pc[getter] ? pc[getter].sdp : ''")
private external fun jsDescriptionSdp(
    pc: JsRtcPeerConnection,
    getter: JsString,
): JsString

@JsFun("(pc, ok, no) => { pc.createOffer().then((o) => ok(o.sdp), (e) => no(e.name, e.message)); }")
private external fun jsCreateOffer(
    pc: JsRtcPeerConnection,
    done: (JsString) -> Unit,
    refused: (JsString, JsString) -> Unit,
)

@JsFun("(pc, ok, no) => { pc.createAnswer().then((a) => ok(a.sdp), (e) => no(e.name, e.message)); }")
private external fun jsCreateAnswer(
    pc: JsRtcPeerConnection,
    done: (JsString) -> Unit,
    refused: (JsString, JsString) -> Unit,
)

@JsFun("(pc, ok, no) => { pc.setLocalDescription().then(() => ok(''), (e) => no(e.name, e.message)); }")
private external fun jsSetLocalByState(
    pc: JsRtcPeerConnection,
    done: (JsString) -> Unit,
    refused: (JsString, JsString) -> Unit,
)

@JsFun(
    "(pc, type, sdp, ok, no) => { pc.setLocalDescription(sdp ? { type, sdp } : { type })" +
        ".then(() => ok(''), (e) => no(e.name, e.message)); }",
)
private external fun jsSetLocal(
    pc: JsRtcPeerConnection,
    type: JsString,
    sdp: JsString,
    done: (JsString) -> Unit,
    refused: (JsString, JsString) -> Unit,
)

@JsFun("(pc, type, sdp, ok, no) => { pc.setRemoteDescription({ type, sdp }).then(() => ok(''), (e) => no(e.name, e.message)); }")
private external fun jsSetRemote(
    pc: JsRtcPeerConnection,
    type: JsString,
    sdp: JsString,
    done: (JsString) -> Unit,
    refused: (JsString, JsString) -> Unit,
)

@JsFun(
    """(pc, line, mid, index, ufrag, ok, no) => {
        const c = { candidate: line };
        if (mid) c.sdpMid = mid;
        if (index >= 0) c.sdpMLineIndex = index;
        if (ufrag) c.usernameFragment = ufrag;
        pc.addIceCandidate(c).then(() => ok(''), (e) => no(e.name, e.message));
    }""",
)
private external fun jsAddIceCandidate(
    pc: JsRtcPeerConnection,
    line: JsString,
    mid: JsString,
    index: Int,
    ufrag: JsString,
    done: (JsString) -> Unit,
    refused: (JsString, JsString) -> Unit,
)

@JsFun(
    "(pc, label, init, no) => { try { return pc.createDataChannel(label, JSON.parse(init)); } " +
        "catch (e) { no(e.name, e.message); return null; } }",
)
private external fun jsCreateDataChannel(
    pc: JsRtcPeerConnection,
    label: JsString,
    initJson: JsString,
    refused: (JsString, JsString) -> Unit,
): JsRtcDataChannel?

@JsFun("(pc) => { pc.restartIce(); }")
private external fun jsRestartIce(pc: JsRtcPeerConnection)

@JsFun("(pc) => { pc.close(); }")
private external fun jsClosePeer(pc: JsRtcPeerConnection)

@JsFun("(dc) => { dc.binaryType = 'arraybuffer'; }")
private external fun jsSetArrayBuffer(dc: JsRtcDataChannel)

@JsFun("(dc) => dc.label")
private external fun jsLabel(dc: JsRtcDataChannel): JsString

@JsFun("(dc) => dc.protocol")
private external fun jsProtocol(dc: JsRtcDataChannel): JsString

@JsFun("(dc) => dc.ordered")
private external fun jsOrdered(dc: JsRtcDataChannel): Boolean

@JsFun("(dc) => dc.negotiated")
private external fun jsNegotiated(dc: JsRtcDataChannel): Boolean

@JsFun("(dc) => (dc.maxRetransmits == null ? -1 : dc.maxRetransmits)")
private external fun jsMaxRetransmits(dc: JsRtcDataChannel): Int

@JsFun("(dc) => (dc.maxPacketLifeTime == null ? -1 : dc.maxPacketLifeTime)")
private external fun jsMaxPacketLifeTime(dc: JsRtcDataChannel): Int

@JsFun("(dc) => (dc.id == null ? -1 : dc.id)")
private external fun jsId(dc: JsRtcDataChannel): Int

@JsFun("(dc) => dc.readyState")
private external fun jsReadyState(dc: JsRtcDataChannel): JsString

@JsFun("(dc) => dc.bufferedAmount")
private external fun jsBufferedAmount(dc: JsRtcDataChannel): Double

@JsFun("(dc, threshold) => { dc.bufferedAmountLowThreshold = threshold; }")
private external fun jsSetLowThreshold(
    dc: JsRtcDataChannel,
    threshold: Double,
)

@JsFun(
    """(dc, open, text, binary, low, close) => {
        dc.onopen = () => open();
        dc.onbufferedamountlow = () => low();
        dc.onclose = () => close();
        dc.onmessage = (e) => {
            const d = e.data;
            if (typeof d === 'string') { text(d); return; }
            const bytes = new Uint8Array(d);
            let s = '';
            for (let i = 0; i < bytes.length; i++) s += bytes[i].toString(16).padStart(2, '0');
            binary(s);
        };
    }""",
)
private external fun jsListen(
    dc: JsRtcDataChannel,
    open: () -> Unit,
    text: (JsString) -> Unit,
    binary: (JsString) -> Unit,
    low: () -> Unit,
    close: () -> Unit,
)

@JsFun("(dc, text) => { try { dc.send(text); return ''; } catch (e) { return e.name + '\\n' + e.message; } }")
private external fun jsSendText(
    dc: JsRtcDataChannel,
    text: JsString,
): JsString

@JsFun(
    """(dc, hex) => {
        const bytes = new Uint8Array(hex.length / 2);
        for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(hex.substr(i * 2, 2), 16);
        try { dc.send(bytes); return ''; } catch (e) { return e.name + '\n' + e.message; }
    }""",
)
private external fun jsSendHex(
    dc: JsRtcDataChannel,
    hex: JsString,
): JsString

@JsFun("(dc) => { dc.close(); }")
private external fun jsCloseChannel(dc: JsRtcDataChannel)

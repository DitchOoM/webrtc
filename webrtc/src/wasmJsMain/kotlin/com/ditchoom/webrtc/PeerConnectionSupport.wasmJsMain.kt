@file:OptIn(ExperimentalWasmJsInterop::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.IceServerCredentials
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.SctpReliability
import com.ditchoom.webrtc.sctp.datachannel.ChannelStream
import com.ditchoom.webrtc.sctp.datachannel.Connection
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.await
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toJsString

/**
 * The browser [PeerConnectionSupport] (wasmJs). wasmJs is a browser target where — like js — we **wrap,
 * not reimplement** (ARCHITECTURE §1.1): there is no real-UDP binder on wasm (socket-udp has no wasm target), so a
 * [NativePeerConnection] cannot run here and delegation to the browser `RTCPeerConnection` is the only
 * path.
 *
 * This is the same delegation the js actual provides (`PeerConnectionSupport.jsMain.kt`), expressed
 * through the **wasm JS-interop encoding** (`external interface : JsAny` handles + `@JsFun` bridges +
 * `JsString`) instead of js `dynamic` — the pattern buffer-crypto's WebCrypto bridges use. Data-channel
 * payloads cross the wasm↔JS boundary as **lowercase hex `JsString`** (byte-faithful, no `ByteArray` and
 * no webgl typed-array externals): the send side hex-encodes a [ReadBuffer]; the receive side decodes a
 * hex string — text or binary — back into one. This actual delegates
 * for real (Karma-tested via the loopback in `wasmJsTest`), not `NotImplementedError`.
 */
public actual fun peerConnectionSupport(): PeerConnectionSupport =
    if (jsRtcPeerConnectionAvailable()) {
        WasmJsBrowserSupport
    } else {
        // Outside a browser this target can host nothing, and the KDoc above already said why — there is
        // no wasm `socket-udp` actual, so a NativePeerConnection has no channel to bind. Returning
        // `Native` here (as this did) contradicted that sentence three lines up: it named a path the
        // platform cannot walk. webrtc#126.
        PeerConnectionSupport.Unavailable(PeerConnectionUnavailableReason.NoDatagramTransport)
    }

private object WasmJsBrowserSupport : PeerConnectionSupport.BrowserDelegated {
    override fun create(
        scope: CoroutineScope,
        iceServers: List<IceServer>,
    ): RtcPeerConnection = WasmBrowserPeerConnection(iceServers)
}

@OptIn(ExternalRtcPeerConnectionImplementation::class)
private class WasmBrowserPeerConnection(
    iceServers: List<IceServer>,
) : RtcPeerConnection {
    private val pc: JsRtcPeerConnection = jsNewRtcPeerConnection(iceServersJson(iceServers).toJsString())

    private val _connectionState = MutableStateFlow<PeerConnectionState>(PeerConnectionState.New)
    override val connectionState: StateFlow<PeerConnectionState> get() = _connectionState

    private val _signalingState = MutableStateFlow<SignalingState>(SignalingState.Stable)
    override val signalingState: StateFlow<SignalingState> get() = _signalingState

    private val _negotiation = MutableStateFlow<Negotiation>(Negotiation.Stable(Negotiation.Settled.Nothing))
    override val negotiation: StateFlow<Negotiation> get() = _negotiation

    /** After every step. The browser's event has no end of its own: the need is over as soon as an exchange is under way. */
    private fun readNegotiation() {
        _negotiation.value =
            negotiationOf(
                jsSignalingState(pc).toString(),
                currentLocal = textOf("currentLocalDescription"),
                currentRemote = textOf("currentRemoteDescription"),
                pendingLocal = textOf("pendingLocalDescription"),
                pendingRemote = textOf("pendingRemoteDescription"),
            )
        if (_negotiation.value !is Negotiation.Stable) _negotiationNeeded.value = NegotiationNeed.NotNeeded
    }

    private fun textOf(getter: String): BrowserText {
        val type = jsDescriptionType(pc, getter.toJsString()).toString()
        return if (type.isEmpty()) BrowserText.None else BrowserText.Of(type, jsDescriptionSdp(pc, getter.toJsString()).toString())
    }

    private val candidateChannel = Channel<IceTrickle>(Channel.UNLIMITED)
    override val localIceCandidates: ReceiveChannel<IceTrickle> get() = candidateChannel

    override val diagnostics: SharedFlow<SessionDiagnostic> = MutableSharedFlow()

    private val dataChannelChannel = Channel<Connection<DataChannelPayload>>(Channel.UNLIMITED)
    override val incomingDataChannels: ReceiveChannel<Connection<DataChannelPayload>> get() = dataChannelChannel

    private val _negotiationNeeded = MutableStateFlow<NegotiationNeed>(NegotiationNeed.NotNeeded)
    override val negotiationNeeded: StateFlow<NegotiationNeed> get() = _negotiationNeeded

    init {
        jsOnIceCandidate(pc) { line, mid, index, ufrag ->
            candidateChannel.trySend(iceTrickleOf(line.toString(), mid.toString(), index, ufrag.toString()))
        }
        jsOnNegotiationNeeded(pc) { _negotiationNeeded.value = NegotiationNeed.Needed(setOf(NegotiationNeed.Reason.Platform)) }
        jsOnDataChannel(pc) { dc -> dataChannelChannel.trySend(WasmBrowserDataChannel(dc)) }
        jsOnConnectionStateChange(pc) { s -> _connectionState.value = mapConnectionState(s.toString()) }
        jsOnSignalingStateChange(pc) { s ->
            mapSignalingState(s.toString())?.let { _signalingState.value = it }
            readNegotiation()
        }
    }

    override suspend fun createDataChannel(config: DataChannelConfig): Connection<DataChannelPayload> =
        WasmBrowserDataChannel(jsCreateDataChannel(pc, config.label.toJsString(), dataChannelInitJson(config).toJsString()))

    override suspend fun createOffer(): Description.Offer = Description.Offer(jsCreateOffer(pc).await<JsString>().toString())

    override suspend fun createAnswer(): Description.Answer = Description.Answer(jsCreateAnswer(pc).await<JsString>().toString())

    override suspend fun setLocalDescription(): Description {
        jsSetLocalDescriptionByState(pc).await<JsAny?>()
        readNegotiation()
        val getter = "localDescription".toJsString()
        val sdp = jsDescriptionSdp(pc, getter).toString()
        return if (jsDescriptionType(pc, getter).toString() == SdpType.Offer.token) Description.Offer(sdp) else Description.Answer(sdp)
    }

    override suspend fun setLocalDescription(description: Description) = setLocal(description.type.sdpType, description.sdp)

    override suspend fun rollback() = setLocal(SdpType.Rollback, "") // the bridge leaves the text out for this type

    private suspend fun setLocal(
        type: SdpType,
        sdp: String,
    ) {
        jsSetLocalDescription(pc, type.token.toJsString(), sdp.toJsString()).await<JsAny?>()
        readNegotiation()
    }

    override suspend fun setRemoteDescription(description: Description) {
        val type = description.type.sdpType.token
        jsSetRemoteDescription(pc, type.toJsString(), description.sdp.toJsString()).await<JsAny?>()
        readNegotiation()
    }

    override suspend fun addIceCandidate(candidate: IceTrickle) {
        // An absent `usernameFragment` means "this generation", per spec.
        val ufrag =
            when (val generation = candidate.generation) {
                CandidateGeneration.Untagged -> null
                is CandidateGeneration.Tagged -> generation.ufrag.value.toJsString()
            }
        when (candidate) {
            is IceTrickle.Candidate ->
                when (val section = candidate.section) {
                    is MediaSection.ByMid -> jsAddIceCandidate(pc, candidate.line.toJsString(), section.mid.value.toJsString(), null, ufrag)
                    is MediaSection.ByIndex -> jsAddIceCandidate(pc, candidate.line.toJsString(), null, section.index.toJsNumber(), ufrag)
                }
            // An empty line ends the generation, in every section when none is named.
            is IceTrickle.EndOfCandidates -> jsAddIceCandidate(pc, "".toJsString(), null, null, ufrag)
        }.await<JsAny?>()
    }

    // 1:1 with the native stack, which is why restartIce() was specified as deferred-intent rather than
    // immediate: `RTCPeerConnection.restartIce()` also just marks the next offer, and fires
    // negotiationneeded. Nothing to emulate.
    override suspend fun restartIce() {
        jsRestartIce(pc)
    }

    override suspend fun close() {
        jsCloseRtcPeerConnection(pc)
        candidateChannel.close()
        dataChannelChannel.close()
        _negotiationNeeded.value = NegotiationNeed.NotNeeded
        _connectionState.value = PeerConnectionState.Closed
        _signalingState.value = SignalingState.Closed
        _negotiation.value = Negotiation.Closed
    }
}

private class WasmBrowserDataChannel(
    private val dc: JsRtcDataChannel,
) : Connection<DataChannelPayload> {
    private val inbound = Channel<DataChannelPayload>(Channel.UNLIMITED)
    private val opened = CompletableDeferred<Unit>()

    override val stream: ChannelStream
        get() = jsDataChannelId(dc).let { if (it < 0) ChannelStream.None else ChannelStream.Open(StreamId(it)) }

    init {
        jsDataChannelSetArrayBuffer(dc)
        if (jsDataChannelReadyState(dc).toString() == "open") opened.complete(Unit)
        jsDataChannelOnOpen(dc) { opened.complete(Unit) }
        // The bridge reports WHICH kind of message arrived alongside the payload. It used to hand back
        // hex for both, which kept a text message from being corrupted but threw away the very fact this
        // type exists to carry — every browser message arrived here indistinguishable from binary.
        jsDataChannelOnMessage(dc) { isText, body ->
            val payload =
                if (isText) {
                    DataChannelPayload.Text(body.toString())
                } else {
                    DataChannelPayload.Binary(hexToReadBuffer(body.toString()))
                }
            inbound.trySend(payload)
        }
        jsDataChannelOnClose(dc) { inbound.close() }
    }

    override suspend fun send(message: DataChannelPayload) {
        opened.await()
        when (message) {
            // A real JS string, so the peer's `event.data` is a String rather than an ArrayBuffer.
            is DataChannelPayload.Text -> jsDataChannelSendText(dc, message.text.toString().toJsString())
            is DataChannelPayload.Binary -> jsDataChannelSend(dc, readBufferToHex(message.bytes).toJsString())
        }
    }

    override fun receive(): Flow<DataChannelPayload> = inbound.receiveAsFlow()

    override suspend fun close() {
        jsDataChannelClose(dc)
        inbound.close()
    }
}

// ── mapping helpers (shared shape with the js actual) ──

private fun mapConnectionState(state: String): PeerConnectionState =
    when (state) {
        "new" -> PeerConnectionState.New
        // "disconnected" is a *transient* W3C ICE state that routinely recovers — report a non-terminal
        // Connecting, never Closed, so a collector doesn't tear down a recoverable session.
        "connecting", "disconnected" -> PeerConnectionState.Connecting
        "connected" -> PeerConnectionState.Connected(SelectedPath.Opaque)
        "failed" -> PeerConnectionState.Failed(PeerConnectionFailureReason.Unknown("RTCPeerConnection connectionState=failed"))
        "closed" -> PeerConnectionState.Closed
        else -> PeerConnectionState.Connecting
    }

private fun mapSignalingState(state: String): SignalingState? =
    when (state) {
        "stable" -> SignalingState.Stable
        "have-local-offer" -> SignalingState.HaveLocalOffer
        "have-remote-offer" -> SignalingState.HaveRemoteOffer
        "have-local-pranswer" -> SignalingState.HaveLocalPrAnswer
        "have-remote-pranswer" -> SignalingState.HaveRemotePrAnswer
        "closed" -> SignalingState.Closed
        else -> null
    }

// RTCConfiguration { iceServers: [{ urls, username?, credential? }] } as JSON (parsed in the bridge).
private fun iceServersJson(iceServers: List<IceServer>): String =
    buildString {
        append("{\"iceServers\":[")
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

// RTCDataChannelInit — ordered/reliability/protocol forwarded so they aren't dropped to browser defaults.
private fun dataChannelInitJson(config: DataChannelConfig): String =
    buildString {
        append("{\"ordered\":").append(config.delivery == DeliveryOrder.Ordered)
        when (val r = config.reliability) {
            SctpReliability.Reliable -> Unit
            is SctpReliability.MaxRetransmits -> append(",\"maxRetransmits\":").append(r.maxRetransmits)
            is SctpReliability.MaxLifetime -> append(",\"maxPacketLifeTime\":").append(r.maxLifetime.inWholeMilliseconds.toInt())
        }
        if (config.protocol.isNotEmpty()) append(",\"protocol\":\"").append(jsonEscape(config.protocol)).append("\"")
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
    // BufferFactory.Default is correct HERE, and is not a missed seam: on the browser-delegated path the
    // whole stack is the browser's own RTCPeerConnection, `create(scope, iceServers)` takes no config, and
    // so there is no consumer-injected factory in play to honour. Every allocation the PURE-KOTLIN stack
    // makes routes through an injected factory (see webrtc-stun / SctpConfig / IceConfig).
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

// ── the wasm↔JS bridge: opaque handles + @JsFun shims (RTCPeerConnection / RTCDataChannel) ──

private external interface JsRtcPeerConnection : JsAny

private external interface JsRtcDataChannel : JsAny

@JsFun("() => (typeof RTCPeerConnection !== 'undefined')")
private external fun jsRtcPeerConnectionAvailable(): Boolean

@JsFun("(cfgJson) => new RTCPeerConnection(JSON.parse(cfgJson))")
private external fun jsNewRtcPeerConnection(cfgJson: JsString): JsRtcPeerConnection

// The null candidate after the last end only says that the ends have been said.
@JsFun(
    "(pc, cb) => { pc.onicecandidate = (e) => { const c = e.candidate; " +
        "if (c) cb(c.candidate, c.sdpMid || '', c.sdpMLineIndex || 0, c.usernameFragment || ''); }; }",
)
private external fun jsOnIceCandidate(
    pc: JsRtcPeerConnection,
    cb: (JsString, JsString, Int, JsString) -> Unit,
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

@JsFun("(pc, cb) => { pc.onsignalingstatechange = () => cb(pc.signalingState); }")
private external fun jsOnSignalingStateChange(
    pc: JsRtcPeerConnection,
    cb: (JsString) -> Unit,
)

// Match by m-line index only (single m=application section): a hardcoded sdpMid would reject a candidate
// whose remote description used a different mid.
@JsFun("(pc, label, initJson) => pc.createDataChannel(label, JSON.parse(initJson))")
private external fun jsCreateDataChannel(
    pc: JsRtcPeerConnection,
    label: JsString,
    initJson: JsString,
): JsRtcDataChannel

@JsFun("(pc) => pc.createOffer().then((o) => o.sdp)")
private external fun jsCreateOffer(pc: JsRtcPeerConnection): Promise<JsString>

@JsFun("(pc) => pc.createAnswer().then((a) => a.sdp)")
private external fun jsCreateAnswer(pc: JsRtcPeerConnection): Promise<JsString>

@JsFun("(pc) => pc.setLocalDescription()")
private external fun jsSetLocalDescriptionByState(pc: JsRtcPeerConnection): Promise<JsAny?>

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

@JsFun("(pc) => pc.signalingState")
private external fun jsSignalingState(pc: JsRtcPeerConnection): JsString

@JsFun("(pc, type, sdp) => pc.setLocalDescription(type === 'rollback' ? { type } : { type, sdp })")
private external fun jsSetLocalDescription(
    pc: JsRtcPeerConnection,
    type: JsString,
    sdp: JsString,
): Promise<JsAny?>

@JsFun("(pc, type, sdp) => pc.setRemoteDescription({ type, sdp })")
private external fun jsSetRemoteDescription(
    pc: JsRtcPeerConnection,
    type: JsString,
    sdp: JsString,
): Promise<JsAny?>

@JsFun(
    "(pc, line, mid, index, ufrag) => pc.addIceCandidate({ candidate: line, sdpMid: mid, sdpMLineIndex: index, usernameFragment: ufrag })",
)
private external fun jsAddIceCandidate(
    pc: JsRtcPeerConnection,
    line: JsString,
    mid: JsString?,
    index: JsNumber?,
    ufrag: JsString?,
): Promise<JsAny?>

@JsFun("(pc, cb) => { pc.onnegotiationneeded = () => cb(); }")
private external fun jsOnNegotiationNeeded(
    pc: JsRtcPeerConnection,
    cb: () -> Unit,
)

@JsFun("(pc) => { pc.restartIce(); }")
private external fun jsRestartIce(pc: JsRtcPeerConnection)

@JsFun("(pc) => { pc.close(); }")
private external fun jsCloseRtcPeerConnection(pc: JsRtcPeerConnection)

@JsFun("(dc) => { dc.binaryType = 'arraybuffer'; }")
private external fun jsDataChannelSetArrayBuffer(dc: JsRtcDataChannel)

@JsFun("(dc) => (dc.id == null ? -1 : dc.id)")
private external fun jsDataChannelId(dc: JsRtcDataChannel): Int

@JsFun("(dc) => dc.readyState")
private external fun jsDataChannelReadyState(dc: JsRtcDataChannel): JsString

@JsFun("(dc, cb) => { dc.onopen = () => cb(); }")
private external fun jsDataChannelOnOpen(
    dc: JsRtcDataChannel,
    cb: () -> Unit,
)

@JsFun("(dc, cb) => { dc.onclose = () => cb(); }")
private external fun jsDataChannelOnClose(
    dc: JsRtcDataChannel,
    cb: () -> Unit,
)

// Report the message KIND with the payload: a text message crosses as its own characters, a binary one
// as lowercase hex. Passing text through as a string (rather than TextEncoding it to hex and decoding
// again on this side) also removes a UTF-8 round trip that could not fail but did cost two copies.
@JsFun(
    """(dc, cb) => {
        dc.onmessage = (e) => {
            const d = e.data;
            if (typeof d === 'string') { cb(true, d); return; }
            const bytes = new Uint8Array(d);
            let s = '';
            for (let i = 0; i < bytes.length; i++) s += bytes[i].toString(16).padStart(2, '0');
            cb(false, s);
        };
    }""",
)
private external fun jsDataChannelOnMessage(
    dc: JsRtcDataChannel,
    cb: (Boolean, JsString) -> Unit,
)

@JsFun("""(dc, text) => { dc.send(text); }""")
private external fun jsDataChannelSendText(
    dc: JsRtcDataChannel,
    text: JsString,
)

@JsFun(
    """(dc, hex) => {
        const bytes = new Uint8Array(hex.length / 2);
        for (let i = 0; i < bytes.length; i++) bytes[i] = parseInt(hex.substr(i * 2, 2), 16);
        dc.send(bytes);
    }""",
)
private external fun jsDataChannelSend(
    dc: JsRtcDataChannel,
    hex: JsString,
)

@JsFun("(dc) => { dc.close(); }")
private external fun jsDataChannelClose(dc: JsRtcDataChannel)

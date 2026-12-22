package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload

/** What a call into the browser came to. */
internal sealed interface BrowserAnswer {
    /** [text] is what it gave back, or empty. */
    class Done(
        val text: String = "",
    ) : BrowserAnswer

    /** It threw, or its promise was rejected, with an error of this [name]. */
    class Refused(
        val name: String,
        val message: String,
    ) : BrowserAnswer
}

/** One of a browser's description getters, which are null where there is none. */
internal sealed interface BrowserText {
    data object None : BrowserText

    class Of(
        val type: String,
        val sdp: String,
    ) : BrowserText
}

/**
 * A browser's `RTCPeerConnection`, as the two JavaScript targets reach it. It is as thin as can be: names and numbers as the browser has
 * them, and no decision. Those are in [BrowserPeerConnection], once and tested without a browser.
 */
internal interface BrowserPeer {
    val signalingState: String

    /** `sctp.state`, or empty while there is none. */
    val sctpState: String

    /** `sctp.maxMessageSize`: 0 while there is none, infinite when there is no limit. */
    val maxMessageSize: Double

    fun description(getter: String): BrowserText

    fun listen(events: BrowserPeerEvents)

    suspend fun createOffer(): BrowserAnswer

    suspend fun createAnswer(): BrowserAnswer

    suspend fun setLocalDescription(): BrowserAnswer

    /** For a rollback [sdp] is empty and is left out. */
    suspend fun setLocalDescription(
        type: String,
        sdp: String,
    ): BrowserAnswer

    suspend fun setRemoteDescription(
        type: String,
        sdp: String,
    ): BrowserAnswer

    /** An empty [mid] or [ufrag] and a negative [index] are left out. */
    suspend fun addIceCandidate(
        line: String,
        mid: String,
        index: Int,
        ufrag: String,
    ): BrowserAnswer

    /** @throws BrowserRefusal when the browser does not make one. */
    fun createDataChannel(config: DataChannelConfig): BrowserChannel

    fun restartIce()

    fun close()
}

/** What a [BrowserPeer] or its constructor throws where there is no value to answer with. */
internal class BrowserRefusal(
    val answer: BrowserAnswer.Refused,
) : Exception("${answer.name}: ${answer.message}")

internal interface BrowserPeerEvents {
    /** An empty [line] ends the generation. [mid] and [ufrag] are empty where the browser gives none. */
    fun onIceCandidate(
        line: String,
        mid: String,
        index: Int,
        ufrag: String,
    )

    /** The null candidate: gathering is complete. */
    fun onGatheringComplete()

    fun onDataChannel(channel: BrowserChannel)

    fun onConnectionState(state: String)

    fun onSignalingState()

    fun onNegotiationNeeded()
}

/** A browser's `RTCDataChannel`. */
internal interface BrowserChannel {
    /** What it was opened with, for a channel of the peer's. */
    val config: DataChannelConfig

    /** Negative while it has none. */
    val id: Int

    val readyState: String

    val bufferedAmount: Double

    /** From now on [BrowserChannelEvents.onBufferedAmountLow] comes when no more than [threshold] is left. */
    fun tellWhenBufferedAmountIs(threshold: Double)

    fun listen(events: BrowserChannelEvents)

    fun send(text: String): BrowserAnswer

    fun send(bytes: ReadBuffer): BrowserAnswer

    fun close()
}

internal interface BrowserChannelEvents {
    fun onOpen()

    fun onMessage(message: DataChannelPayload)

    fun onBufferedAmountLow()

    fun onClose()
}

/** The error of this name (`DOMException.name`; a `TypeError` and its like have theirs as well). */
internal fun browserErrorOf(name: String): BrowserError =
    when (name) {
        "InvalidStateError" -> BrowserError.InvalidState
        "InvalidModificationError" -> BrowserError.InvalidModification
        "InvalidAccessError" -> BrowserError.InvalidAccess
        "SyntaxError" -> BrowserError.Syntax
        "TypeError" -> BrowserError.Type
        "RangeError" -> BrowserError.Range
        "OperationError", "RTCError" -> BrowserError.Operation
        "NotSupportedError" -> BrowserError.NotSupported
        "NetworkError" -> BrowserError.Network
        else -> BrowserError.Other
    }

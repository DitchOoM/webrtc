@file:OptIn(ProtocolAuthor::class)

package com.ditchoom.webrtc

import com.ditchoom.outcome.Delivery
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedReason
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpRejectReason

/**
 * What a call of this library can answer instead of its value. One tree, and each call answers the part of it that can happen in it, so a `when`
 * over what one call answers has no `else`:
 *
 * | Call | Failure | Cases |
 * |---|---|---|
 * | `createOffer`, `createAnswer` | [NotWritten] | [WrongState], [Ended], [BrowserRefused] |
 * | `setLocalDescription`, `rollback` | [NotApplied] | [WrongState], [Ended], [BrowserRefused] |
 * | `setRemoteDescription` | [RemoteNotApplied] | [WrongState], [UnusableDescription], [Ended], [BrowserRefused] |
 * | `addIceCandidate`, `awaitConnected` | [Ended] | |
 * | `createDataChannel` | [ChannelNotCreated] | [Ended], [BrowserRefused] |
 * | `WebRtc.peerConnection` | [PeerNotCreated] | [WebRtcClosed], [BrowserRefused] |
 * | `DataChannel.send` | [MessageNotSent] | [ChannelOver], [MessageTooLarge], [PathLost], [BrowserRefused] |
 * | `DataChannel.awaitBufferedAmountLow` | [BufferNotAwaited] | [ChannelOver], [PathLost] |
 * | `Description.of` | [UnusableDescription] | |
 * | `IceCandidateInit.toTrickle`, `MediaSection.at` | [UnusableCandidate] | |
 *
 * Every failure has its [kind]: what to do about it. A coroutine that is cancelled is never one of them, and nothing here is thrown.
 */
public sealed interface WebRtcFailure : Failure

/** What `createOffer` and `createAnswer` answer when they write nothing. */
public sealed interface NotWritten : WebRtcFailure

/** What `setLocalDescription` (either form), `setLocalDescriptionWithCandidates` and `rollback` answer when they apply nothing. Nothing has changed then. */
public sealed interface NotApplied : WebRtcFailure

/** What `setRemoteDescription` answers when it applies nothing. Nothing has changed then, and a session that is up goes on. */
public sealed interface RemoteNotApplied : WebRtcFailure

/** What `createDataChannel` answers when it makes no channel. A channel whose id is taken is made, and says so in its state. */
public sealed interface ChannelNotCreated : WebRtcFailure

/** What `WebRtc.peerConnection` answers when it makes none. */
public sealed interface PeerNotCreated : WebRtcFailure

/**
 * What `DataChannel.send` answers when the message is not sent. [delivery] is always [Delivery.Undelivered.NotSent], the contract of `send`: whatever it
 * answers, nothing of the message has been put on the path, so it can be sent again without arriving twice.
 */
public sealed interface MessageNotSent : WebRtcFailure {
    public val delivery: Delivery.Undelivered get() = Delivery.Undelivered.NotSent
}

/** What `DataChannel.awaitBufferedAmountLow` answers when the amount did not fall. */
public sealed interface BufferNotAwaited : WebRtcFailure

/** The connection is over, and [end] says how it ended. What a call of a connection answers to when it is over. */
public class Ended(
    public val end: ConnectionEnd,
) : NotWritten,
    NotApplied,
    RemoteNotApplied,
    ChannelNotCreated {
    override val kind: FailureKind get() = end.failureKind()

    override fun equals(other: Any?): Boolean = other is Ended && other.end == end

    override fun hashCode(): Int = end.hashCode()

    override fun toString(): String = "Failure/WebRtc/Ended(end=$end)"
}

/** Not in this state of the negotiation (W3C `InvalidStateError`), or a local description that is not the last one written. */
public class WrongState(
    public val why: JsepError,
) : NotWritten,
    NotApplied,
    RemoteNotApplied {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun equals(other: Any?): Boolean = other is WrongState && other.why == why

    override fun hashCode(): Int = why.hashCode()

    override fun toString(): String = "Failure/WebRtc/WrongState(why=$why)"
}

/** A description that no session can come of, or that this state does not take: the peer's text, or its order. */
public class UnusableDescription(
    public val why: SdpRejectReason,
) : RemoteNotApplied {
    override val kind: FailureKind get() = FailureKind.peerBroken

    override fun equals(other: Any?): Boolean = other is UnusableDescription && other.why == why

    override fun hashCode(): Int = why.hashCode()

    override fun toString(): String = "Failure/WebRtc/UnusableDescription(why=$why)"
}

/** A browser would not do it, for a reason that has no case of its own here. Only a browser answers it. */
public class BrowserRefused(
    public val why: BrowserError,
) : NotWritten,
    NotApplied,
    RemoteNotApplied,
    ChannelNotCreated,
    PeerNotCreated,
    MessageNotSent {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun equals(other: Any?): Boolean = other is BrowserRefused && other.why == why

    override fun hashCode(): Int = why.hashCode()

    override fun toString(): String = "Failure/WebRtc/BrowserRefused(why=$why)"
}

/** The [WebRtc] that was asked for a connection is closed, by [by]. */
public class WebRtcClosed(
    public val by: Side,
) : PeerNotCreated {
    override val kind: FailureKind get() = if (by == Side.Here) FailureKind.stopped else FailureKind.noConnection

    override fun equals(other: Any?): Boolean = other is WebRtcClosed && other.by == by

    override fun hashCode(): Int = by.hashCode()

    override fun toString(): String = "Failure/WebRtc/WebRtcClosed(by=$by)"
}

/** The channel, or its connection, is over: [end] says how. A channel that was closed in order still sends what it has taken. */
public class ChannelOver(
    public val end: ChannelEnd,
) : MessageNotSent,
    BufferNotAwaited {
    override val kind: FailureKind get() = end.failureKind()

    override fun equals(other: Any?): Boolean = other is ChannelOver && other.end == end

    override fun hashCode(): Int = end.hashCode()

    override fun toString(): String = "Failure/WebRtc/ChannelOver(end=$end)"
}

/** The peer takes no message of this size ([PeerConnection.peerMessageLimit]). */
public class MessageTooLarge(
    public val why: MessageRefusedReason,
) : MessageNotSent {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun equals(other: Any?): Boolean = other is MessageTooLarge && other.why == why

    override fun hashCode(): Int = why.hashCode()

    override fun toString(): String = "Failure/WebRtc/MessageTooLarge(why=$why)"
}

/**
 * The connection is [lost][PeerConnectionState.Lost] for [why], and what waited for the path did not get it. The connection is not over and the channel stays
 * open: wait for [PeerConnectionState.Connected] and ask again. It is the one failure of a send that can go away by itself.
 *
 * What is known of the delivery: the message of the `send` that answers this was not taken by the association, or was taken back from where it waited for
 * room, so nothing of it has been put on the path and it can be sent again without arriving twice ([MessageNotSent.delivery] is
 * [Delivery.Undelivered.NotSent]). That holds for this one message only. Messages that earlier sends were answered `Ok` for are with the association,
 * which delivers them when there is a path again, and loses them only with the connection.
 */
public class PathLost(
    public val why: PeerConnectionFailureReason,
) : MessageNotSent,
    BufferNotAwaited {
    override val kind: FailureKind get() = FailureKind.noConnection

    override fun equals(other: Any?): Boolean = other is PathLost && other.why == why

    override fun hashCode(): Int = why.hashCode()

    override fun toString(): String = "Failure/WebRtc/PathLost(why=$why)"
}

/** A candidate of the peer that names no section, or that a browser would not take. */
public class UnusableCandidate(
    public val why: CandidateRejectReason,
) : WebRtcFailure {
    override val kind: FailureKind get() = FailureKind.peerBroken

    override fun equals(other: Any?): Boolean = other is UnusableCandidate && other.why == why

    override fun hashCode(): Int = why.hashCode()

    override fun toString(): String = "Failure/WebRtc/UnusableCandidate(why=$why)"
}

internal fun ConnectionEnd.failureKind(): FailureKind =
    when (this) {
        is ConnectionEnd.Closed -> if (by == Side.Here) FailureKind.stopped else FailureKind.noConnection
        is ConnectionEnd.Failed -> why.failureKind()
    }

internal fun PeerConnectionFailureReason.failureKind(): FailureKind =
    when (kind()) {
        is WebRtcErrorKind.Network -> FailureKind.noConnection
        is WebRtcErrorKind.Peer -> FailureKind.peerBroken
        else -> FailureKind.unexpected
    }

internal fun ChannelEnd.failureKind(): FailureKind =
    when (this) {
        is ChannelEnd.Closed -> if (by == Side.Here) FailureKind.stopped else FailureKind.noConnection
        is ChannelEnd.ConnectionEnded -> if (by == Side.Here) FailureKind.stopped else FailureKind.noConnection
        is ChannelEnd.Failed -> why.failureKind()
        is ChannelEnd.Refused -> FailureKind.declined
    }

// What a call that threw inside is named in the words of the call that the application made. A kind that the call cannot have is a defect inside: the
// connection is then said to have failed inside, and nothing is thrown.

private fun WebRtcException.defect(): Ended = Ended(ConnectionEnd.Failed(PeerConnectionFailureReason.Internal(cause ?: this)))

internal fun WebRtcException.ended(): Ended =
    when (val k = kind) {
        is WebRtcErrorKind.Closed -> Ended(ConnectionEnd.Closed(k.by))
        is WebRtcErrorKind.Network -> Ended(ConnectionEnd.Failed(k.why))
        is WebRtcErrorKind.Internal -> Ended(ConnectionEnd.Failed(k.why))
        is WebRtcErrorKind.Peer.Failed -> Ended(ConnectionEnd.Failed(k.why))
        else -> defect()
    }

private fun WebRtcException.browserRefused(): BrowserRefused? =
    (kind as? WebRtcErrorKind.UsedWrongly.RefusedByBrowser)?.let { BrowserRefused(it.why) }

internal fun WebRtcException.notWritten(): NotWritten =
    when (val k = kind) {
        is WebRtcErrorKind.UsedWrongly.WrongState -> WrongState(k.why)
        else -> browserRefused() ?: ended()
    }

internal fun WebRtcException.notApplied(): NotApplied = notWritten().let { it as? NotApplied ?: ended() }

internal fun WebRtcException.remoteNotApplied(): RemoteNotApplied =
    when (val k = kind) {
        is WebRtcErrorKind.UsedWrongly.WrongState -> WrongState(k.why)
        is WebRtcErrorKind.Peer.UnusableDescription -> UnusableDescription(k.why)
        else -> browserRefused() ?: ended()
    }

internal fun WebRtcException.channelNotCreated(): ChannelNotCreated = browserRefused() ?: ended()

internal fun WebRtcException.peerNotCreated(): PeerNotCreated =
    when (val k = kind) {
        is WebRtcErrorKind.Closed -> WebRtcClosed(k.by)
        else -> browserRefused() ?: WebRtcClosed(Side.Here)
    }

internal fun WebRtcException.messageNotSent(): MessageNotSent =
    when (val k = kind) {
        is WebRtcErrorKind.UsedWrongly.MessageTooLarge -> MessageTooLarge(k.why)
        is WebRtcErrorKind.PathLost -> PathLost(k.why)
        is WebRtcErrorKind.Closed -> ChannelOver(ChannelEnd.ConnectionEnded(k.by))
        is WebRtcErrorKind.Network -> ChannelOver(ChannelEnd.Failed(k.why))
        is WebRtcErrorKind.Internal -> ChannelOver(ChannelEnd.Failed(k.why))
        is WebRtcErrorKind.Peer.Failed -> ChannelOver(ChannelEnd.Failed(k.why))
        is WebRtcErrorKind.ChannelEnded -> ChannelOver(k.end)
        else -> browserRefused() ?: ChannelOver(ChannelEnd.Failed(PeerConnectionFailureReason.Internal(cause ?: this)))
    }

internal fun WebRtcException.bufferNotAwaited(): BufferNotAwaited =
    messageNotSent().let { it as? BufferNotAwaited ?: ChannelOver(ChannelEnd.Failed(PeerConnectionFailureReason.Internal(cause ?: this))) }

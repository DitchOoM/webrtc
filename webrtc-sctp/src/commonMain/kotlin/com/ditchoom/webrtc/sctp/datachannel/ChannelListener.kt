package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.InternalSctpApi
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpFailureReason
import kotlinx.coroutines.flow.MutableStateFlow

/** How an association ended. */
@InternalSctpApi
public sealed interface AssociationEnd {
    /** One of the two shut it down (RFC 4960 section 9.2), and everything that was sent before had arrived. */
    @InternalSctpApi
    public data object InOrder : AssociationEnd

    /** The peer shut it down and was gone before it had acknowledged everything: what it was sent last may not have arrived. */
    @InternalSctpApi
    public data object PeerLeft : AssociationEnd

    /** What carried it is gone, without a shutdown. */
    @InternalSctpApi
    public data object LinkLost : AssociationEnd

    /** It failed, for [reason]. */
    @InternalSctpApi
    public class Failed(
        public val reason: SctpFailureReason,
    ) : AssociationEnd {
        override fun equals(other: Any?): Boolean = other is Failed && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Failed(reason=$reason)"
    }
}

/**
 * What [otherwise] comes to for an association that was in this state. A peer whose SHUTDOWN was heard has said goodbye, and nothing that is
 * missing after it makes a failure of that: not its last word, not the path.
 */
internal fun SctpAssociationState.endedBy(otherwise: AssociationEnd): AssociationEnd =
    when (this) {
        SctpAssociationState.ShutdownAckSent -> if (otherwise.isSilence) AssociationEnd.InOrder else otherwise
        SctpAssociationState.ShutdownReceived -> if (otherwise.isSilence) AssociationEnd.PeerLeft else otherwise
        SctpAssociationState.Closed,
        SctpAssociationState.CookieWait,
        SctpAssociationState.CookieEchoed,
        SctpAssociationState.Established,
        SctpAssociationState.ShutdownPending,
        SctpAssociationState.ShutdownSent,
        -> otherwise
    }

/** Whether it says no more than that the peer is not there any more. */
private val AssociationEnd.isSilence: Boolean
    get() =
        when (this) {
            AssociationEnd.LinkLost -> true
            is AssociationEnd.Failed ->
                when (reason) {
                    SctpFailureReason.AbortReceived, SctpFailureReason.RetransmissionLimitReached -> true
                    SctpFailureReason.ShutdownTimeout,
                    SctpFailureReason.HandshakeTimeout,
                    SctpFailureReason.PeerRestarted,
                    is SctpFailureReason.ProtocolViolation,
                    is SctpFailureReason.PeerMessageTooLarge,
                    -> false
                }
            AssociationEnd.InOrder, AssociationEnd.PeerLeft -> false
        }

/** How a data channel ended. */
@InternalSctpApi
public sealed interface ChannelEnding {
    /** [DataChannelConnection.close], and the peer has said that everything sent before it has arrived. */
    @InternalSctpApi
    public data object ClosedHere : ChannelEnding

    /** The peer has reset its stream (RFC 8831 section 6.7), after everything it had sent on it. */
    @InternalSctpApi
    public data object ClosedByPeer : ChannelEnding

    /** It never opened. */
    @InternalSctpApi
    public class Refused(
        public val refusal: DataChannelOpenRefusal,
    ) : ChannelEnding {
        override fun equals(other: Any?): Boolean = other is Refused && other.refusal == refusal

        override fun hashCode(): Int = refusal.hashCode()

        override fun toString(): String = "Refused(refusal=$refusal)"
    }

    /** Nobody closed it: its association ended under it. */
    @InternalSctpApi
    public class AssociationOver(
        public val end: AssociationEnd,
    ) : ChannelEnding {
        override fun equals(other: Any?): Boolean = other is AssociationOver && other.end == end

        override fun hashCode(): Int = end.hashCode()

        override fun toString(): String = "AssociationOver(end=$end)"
    }
}

/** Hears what becomes of one data channel, on the machine's loop except where said. It must not block. */
@InternalSctpApi
public interface ChannelListener {
    /** Where the machine writes how much the channel has queued. */
    public val bufferedAmount: MutableStateFlow<BufferedAmount>

    /** What was sent on the channel before it was open. */
    public val waiting: WaitingMessages

    public fun onOpened(connection: DataChannelConnection)

    /**
     * Once, whether it was open before or not. The messages that had arrived can still be received.
     */
    public fun onClosed(ending: ChannelEnding)

    /** Every message that came has been read or given back, and no other comes. On any thread, perhaps more than once, and perhaps before [onClosed]. */
    public fun onNothingUnread()
}

/** Hears of the channels the peer opens, on the machine's loop. It must not block. */
@InternalSctpApi
public interface ChannelArrivals {
    /** The peer opens a channel. The answer hears of it from now on, and of its opening next. */
    public fun onChannel(config: DataChannelConfig): ChannelListener

    /** The association is over. */
    public fun onNoMoreChannels()
}

/** What a send throws whose channel or association is over: nothing of the message was sent. */
@InternalSctpApi
public class SctpClosedException(
    public val ending: ChannelEnding,
    cause: Throwable? = null,
) : Exception("the data channel is over: $ending", cause)

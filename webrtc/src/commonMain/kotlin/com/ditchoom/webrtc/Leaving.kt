package com.ditchoom.webrtc

import com.ditchoom.webrtc.sctp.datachannel.UnreadMessages
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job

/**
 * Done when the application closes the connection or its scope is cancelled, and by nothing else: the peer's end is not one. From then on no message
 * is handed to the application, and what its channels hold unread is given back.
 *
 * It is a child of [owner], which so waits for it and reaches it however long ago the connection ended. It holds nothing of the session itself.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Leaving(
    owner: Job? = null,
    private val report: (SessionDiagnostic) -> Unit = {},
) {
    private val begun = Job(owner)
    val hasBegun: Boolean get() = begun.isCompleted

    fun begin() {
        begun.complete()
    }

    /** Runs [giveBack] when this begins, or now when it has, unless that is taken back before. */
    fun atItsBeginning(giveBack: () -> Unit): DisposableHandle =
        begun.invokeOnCompletion {
            try {
                giveBack()
            } catch (
                @Suppress("TooGenericExceptionCaught") threw: Throwable,
            ) {
                report(SessionDiagnostic.InternalFailure(threw))
            }
        }
}

/** What a reader is told of a channel that ended as [end], when the reading ended as [this]: only who had everything hears that it was all. */
internal fun UnreadMessages.End.of(
    end: ChannelEnd,
    leaving: Leaving,
): ChannelEnd =
    when (this) {
        UnreadMessages.End.AllRead -> end
        UnreadMessages.End.GivenBack ->
            when {
                end != ChannelEnd.Closed(Side.Peer) -> end
                leaving.hasBegun -> ChannelEnd.ConnectionEnded(Side.Here)
                else -> ChannelEnd.Closed(Side.Here)
            }
    }

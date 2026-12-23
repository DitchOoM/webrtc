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

/**
 * What a reader is told of a channel that ended as [end], when the reading ended as [this]. Whoever had everything hears how the channel ended.
 * When we gave some of it back, that was the end of the reading, whoever had ended the channel or its connection before or did it after.
 */
internal fun UnreadMessages.End.of(end: ChannelEnd): ChannelEnd =
    when (this) {
        UnreadMessages.End.AllRead -> end
        UnreadMessages.End.GivenBack.Channel -> ChannelEnd.Closed(Side.Here)
        UnreadMessages.End.GivenBack.Connection -> ChannelEnd.ConnectionEnded(Side.Here)
    }

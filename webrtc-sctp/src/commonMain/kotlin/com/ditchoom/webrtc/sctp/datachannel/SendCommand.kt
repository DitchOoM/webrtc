@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One user message on its way to the association.
 *
 * [payload] is the caller's and is lent for the length of its call. Either the loop takes the message, and then the caller stays until the
 * bytes are copied; or the caller, when it is cancelled, withdraws it, and then the loop never looks at it. Which of the two is one atomic
 * step, so a send that returns has handed its message over and one that throws has not.
 *
 * [wireByteCount] rides along rather than being re-derived on the drive loop, and it is deliberately not `payload.remaining()`: an EMPTY
 * message travels as RFC 8831 §6.6's single `0x00` marker byte, so the buffer's own length would say one where the message is zero. It is the
 * *message's* size — what `a=max-message-size` bounds — measured once, by the caller, from the payload it was handed.
 */
internal class SendCommand(
    val channel: DataChannelConnection,
    val options: SctpSendOptions,
    val payload: ReadBuffer,
    val wireByteCount: Long,
    private val answer: SendAnswer = SendAnswer(),
) : Command {
    val claim: MessageClaim get() = answer.claim

    val isWithdrawn: Boolean get() = claim.isWithdrawn

    /** The loop is about to read [payload], and [taken] or [fail] follows in the same turn. False when the caller has left: then nothing may read it. */
    fun take(): Boolean = claim.take()

    /** The association has the message. */
    fun taken() = answer.taken()

    /** It will not be sent, for [why]. */
    fun fail(why: Throwable) = answer.fail(why)

    suspend fun await() {
        answer.await()
    }
}

/** What the sender of a message hears of it. */
internal class SendAnswer {
    val claim = MessageClaim()
    private val answer = CompletableDeferred<Boolean>()

    fun taken() {
        answer.complete(true)
    }

    /** Nobody has looked at it, and nobody will. */
    fun notTaken() {
        answer.complete(false)
    }

    fun fail(why: Throwable) {
        answer.completeExceptionally(why)
    }

    /** Whether the association has the message; throws when it will not be sent. */
    suspend fun await(): Boolean =
        try {
            answer.await()
        } catch (cancelled: CancellationException) {
            if (claim.withdraw()) throw cancelled
            withContext(NonCancellable) { answer.await() } // it is being copied this moment, and counts as sent
        }
}

/** Whose a message is: taken by the loop or withdrawn by its sender, whichever comes first, and never both. */
internal class MessageClaim {
    private enum class Holder { Nobody, Loop, Sender }

    private val holder = AtomicReference(Holder.Nobody)

    val isWithdrawn: Boolean get() = holder.load() == Holder.Sender

    fun take(): Boolean = holder.compareAndSet(Holder.Nobody, Holder.Loop)

    fun withdraw(): Boolean = holder.compareAndSet(Holder.Nobody, Holder.Sender)
}

@file:OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.InternalSctpApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelIterator
import kotlinx.coroutines.channels.onClosed
import kotlinx.coroutines.channels.onSuccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What has arrived and nobody has read. Each message has one owner at any time: this, until a reader's block begins with it or [giveBack] gets it.
 *
 * A reader waits for the news that there is something, and never for a message itself. So a wait that is cancelled holds nothing that could be
 * lost, and the message is there for the next reader.
 */
@InternalSctpApi
public class UnreadMessages<M : Any>(
    private val giveBack: (M) -> Unit,
) {
    /** How the reading ended. It is decided once, and every reader hears the same. */
    @InternalSctpApi
    public sealed interface End {
        /** The readers had every message that came. */
        @InternalSctpApi
        public data object AllRead : End

        /** The application left before that, by closing this: [abandon] gave a message back, or came while there could be more. */
        @InternalSctpApi
        public enum class GivenBack : End {
            Channel,
            Connection,
        }
    }

    private sealed interface Reading {
        data object GoesOn : Reading

        /** [inside] calls of [abandon] give back what is here. The first of them ends it as [by], and the last one out knows how and completes [end]. */
        class Ending(
            val inside: Int,
            val by: End.GivenBack,
            val soFar: End,
            val end: CompletableDeferred<End>,
        ) : Reading

        class Over(
            val end: End,
        ) : Reading
    }

    private val messages = Channel(Channel.UNLIMITED, onUndeliveredElement = giveBack)
    private val news = Channel<Unit>(Channel.CONFLATED)
    private val reading = AtomicReference<Reading>(Reading.GoesOn)

    /** Whether there is nothing unread and never will be. Once it is so, it stays so. */
    public val isOver: Boolean get() = messages.isClosedForReceive

    /** After [noMore] or [abandon] it is given back at once. */
    public fun add(message: M) {
        if (messages.trySend(message).isFailure) giveBack(message) else tell()
    }

    /** Nothing comes after what is here, which can still be read. */
    public fun noMore() {
        messages.close()
        news.close()
    }

    /**
     * Nobody reads any more, because the application has closed [what]: what is here is given back, and so is what still comes. From any thread, also
     * from several at once: whichever returns first, nothing is unread then and no further block begins. One that runs beside it may still be giving
     * back the one message it has in hand. A reader may take the last message beside it, and then nothing was given back. After the reading is over
     * it does nothing.
     */
    public fun abandon(what: End.GivenBack) {
        val by = (enter(what) as? Reading.Ending ?: return).by
        var found: End = End.AllRead
        try {
            if (messages.close()) found = by // more could have come
            while (true) {
                val unread = messages.tryReceive().getOrNull() ?: break
                found = by
                giveBack(unread)
            }
        } finally {
            try {
                news.close()
                messages.cancel() // gives back the rest when one could not be
            } finally {
                leave(found)
            }
        }
    }

    /** Joins those who give back, unless the reading is over: then nothing is here. */
    private fun enter(what: End.GivenBack): Reading {
        while (true) {
            val before = reading.load()
            val after =
                when (before) {
                    Reading.GoesOn -> Reading.Ending(1, what, End.AllRead, CompletableDeferred())
                    is Reading.Ending -> Reading.Ending(before.inside + 1, before.by, before.soFar, before.end)
                    is Reading.Over -> return before
                }
            if (reading.compareAndSet(before, after)) return after
        }
    }

    /** Only the last one out knows that nobody gives anything back any more. */
    private fun leave(found: End) {
        while (true) {
            val before = reading.load() as? Reading.Ending ?: return
            val end = if (found == End.AllRead) before.soFar else found
            val isLast = before.inside == 1
            val after = if (isLast) Reading.Over(end) else Reading.Ending(before.inside - 1, before.by, end, before.end)
            if (!reading.compareAndSet(before, after)) continue
            if (isLast) before.end.complete(end)
            return
        }
    }

    /**
     * Hands [block] every message in order, and says how that ended. A caller that is cancelled takes no further message, and calling this again goes
     * on with the next one.
     */
    public suspend fun each(block: suspend (M) -> Unit): End = eachInline { block(it) }

    /** [each] without a coroutine frame for every message. */
    internal suspend inline fun eachInline(block: (M) -> Unit): End {
        currentCoroutineContext().ensureActive()
        val told = news.iterator()
        while (true) {
            if (messages.isEmpty) {
                awaitNews(told)
                continue
            }
            val next = messages.tryReceive()
            next.onSuccess {
                if (!messages.isEmpty) tell() // for a reader that waits beside this one
                block(it)
                currentCoroutineContext().ensureActive()
            }
            next.onClosed { return allRead() }
        }
    }

    /** A reader found nothing, and nothing comes: that was all, unless [abandon] took a part of it. */
    private suspend fun allRead(): End =
        when (val before = reading.compareAndExchange(Reading.GoesOn, Reading.Over(End.AllRead))) {
            Reading.GoesOn -> End.AllRead
            is Reading.Ending -> before.end.await()
            is Reading.Over -> before.end
        }

    /** Inline, because then the waits of one reader share the one continuation it has. */
    private suspend inline fun awaitNews(told: ChannelIterator<Unit>) {
        try {
            if (told.hasNext()) told.next()
        } catch (left: CancellationException) {
            news.trySend(Unit) // it may have been told already, and then another reader has to know
            throw left
        }
    }

    /** One is enough for every reader: whoever takes it looks after what was here before, and tells the next one when there is more. */
    private fun tell() {
        if (news.isEmpty) news.trySend(Unit)
    }
}

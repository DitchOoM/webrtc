@file:OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.InternalSctpApi
import kotlinx.coroutines.CancellationException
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
    /** How the reading ended. */
    @InternalSctpApi
    public enum class End {
        /** A reader had every message that came. */
        AllRead,

        /** [abandon] came first. */
        GivenBack,
    }

    private sealed interface Reading {
        data object GoesOn : Reading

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

    /** Nobody reads any more: what is here is given back, and so is what still comes. From any thread. */
    public fun abandon() {
        over(if (isOver) End.AllRead else End.GivenBack)
        messages.cancel()
        news.close()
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
            next.onClosed { return over(End.AllRead) }
        }
    }

    /** The first end stands. */
    private fun over(end: End): End =
        when (val before = reading.compareAndExchange(Reading.GoesOn, Reading.Over(end))) {
            Reading.GoesOn -> end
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

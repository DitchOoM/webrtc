package com.ditchoom.webrtc.sctp.datachannel

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * Two messages are there, one more may come and then none. A reader reads to the end while the application closes the channel, and its connection.
 * Whatever the order: when any of the two closes returns, nothing is unread and no block begins; every reader hears the same, and that this was all
 * only when nothing was given back.
 *
 * The steps are those of [UnreadMessages], written out: the checker switches threads between them, and hardly ever inside the class itself.
 */
abstract class EndOfReadingModel {
    internal sealed interface Reading {
        data object GoesOn : Reading

        class Ending(
            val inside: Int,
            val by: UnreadMessages.End,
            val soFar: UnreadMessages.End,
        ) : Reading

        class Over(
            val end: UnreadMessages.End,
        ) : Reading
    }

    /** What a reader heard. One that finds the reading ending waits for what it ends as. */
    private sealed interface Told {
        data object Nothing : Told

        data object WhatItEndsAs : Told

        class This(
            val end: UnreadMessages.End,
        ) : Told
    }

    internal val reading = AtomicReference<Reading>(Reading.GoesOn)

    /** Twice the number of messages, and one more when it is closed. */
    private val queue = AtomicInteger(2 * 2)
    private val came = AtomicInteger(2)
    private val read = AtomicInteger()
    private val givenBack = AtomicInteger()
    private val cutShort = AtomicInteger()
    private val closesReturned = AtomicInteger()
    private val unreadAfterAClose = AtomicInteger()
    private val begunAfterAClose = AtomicInteger()
    private val told = List(2) { AtomicReference<Told>(Told.Nothing) }

    internal val isOver: Boolean get() = queue.get() == 1

    /** Whether more could have come. */
    internal fun closeTheQueue(): Boolean = shut().also { if (it) cutShort.set(1) }

    private fun shut(): Boolean {
        while (true) {
            val before = queue.get()
            if (before % 2 == 1) return false
            if (queue.compareAndSet(before, before + 1)) return true
        }
    }

    private fun take(): Boolean {
        while (true) {
            val before = queue.get()
            if (before < 2) return false
            if (queue.compareAndSet(before, before - 2)) return true
        }
    }

    internal fun giveBackOne(): Boolean = take().also { if (it) givenBack.incrementAndGet() }

    /** Closes the queue and empties it: [by] when that cut anything short. */
    internal fun drain(by: UnreadMessages.End): UnreadMessages.End {
        var found: UnreadMessages.End = if (closeTheQueue()) by else UnreadMessages.End.AllRead
        while (giveBackOne()) found = by
        return found
    }

    private fun readToTheEnd(me: Int) {
        while (true) {
            val late = closesReturned.get() > 0
            if (take()) {
                read.incrementAndGet()
                if (late) begunAfterAClose.set(1)
            } else {
                if (queue.get() % 2 == 0) return // it would wait for news
                if (isOver) break
            }
        }
        val all = Reading.Over(UnreadMessages.End.AllRead)
        while (true) {
            when (val before = reading.get()) {
                Reading.GoesOn -> if (!reading.compareAndSet(before, all)) continue else told[me].set(Told.This(all.end))
                is Reading.Ending -> told[me].set(Told.WhatItEndsAs)
                is Reading.Over -> told[me].set(Told.This(before.end))
            }
            return
        }
    }

    internal abstract fun abandon(what: UnreadMessages.End.GivenBack)

    private fun close(what: UnreadMessages.End.GivenBack) {
        abandon(what)
        if (!isOver) unreadAfterAClose.set(1)
        closesReturned.incrementAndGet()
    }

    @Operation(runOnce = true)
    fun read() = readToTheEnd(0)

    @Operation(runOnce = true)
    fun readAgain() = readToTheEnd(1)

    @Operation(runOnce = true)
    fun add() {
        came.incrementAndGet()
        while (true) {
            val before = queue.get()
            if (before % 2 == 1) {
                givenBack.incrementAndGet()
                return
            }
            if (queue.compareAndSet(before, before + 2)) return
        }
    }

    @Operation(runOnce = true)
    fun noMore() {
        shut()
    }

    @Operation(runOnce = true)
    fun closeTheChannel() = close(UnreadMessages.End.GivenBack.Channel)

    @Operation(runOnce = true)
    fun closeTheConnection() = close(UnreadMessages.End.GivenBack.Connection)

    @Validate
    fun whatWasToldIsWhatHappened() {
        check(unreadAfterAClose.get() == 0) { "a close returned with messages unread" }
        check(begunAfterAClose.get() == 0) { "a block began after a close" }
        check(read.get() + givenBack.get() == came.get()) { "a message was lost" }
        val end = reading.get()
        check(end is Reading.Over) { "a reader waits for ever" }
        val answers =
            told.mapNotNull {
                when (val heard = it.get()) {
                    Told.Nothing -> null
                    Told.WhatItEndsAs -> end.end
                    is Told.This -> heard.end
                }
            }
        check(answers.all { it == end.end }) { "the answer changed" }
        val wasAll = givenBack.get() == 0 && cutShort.get() == 0
        check((end.end == UnreadMessages.End.AllRead) == wasAll) { "it was told what did not happen" }
    }
}

/** What [UnreadMessages] does. */
class TheLastOneOutDecides : EndOfReadingModel() {
    override fun abandon(what: UnreadMessages.End.GivenBack) {
        val by = enter(what) ?: return
        leave(drain(by))
    }

    private fun enter(what: UnreadMessages.End): UnreadMessages.End? {
        while (true) {
            val before = reading.get()
            val after =
                when (before) {
                    Reading.GoesOn -> Reading.Ending(1, what, UnreadMessages.End.AllRead)
                    is Reading.Ending -> Reading.Ending(before.inside + 1, before.by, before.soFar)
                    is Reading.Over -> return null
                }
            if (reading.compareAndSet(before, after)) return after.by
        }
    }

    private fun leave(found: UnreadMessages.End) {
        while (true) {
            val before = reading.get() as Reading.Ending
            val end = if (before.soFar == UnreadMessages.End.AllRead) found else before.soFar
            val after = if (before.inside == 1) Reading.Over(end) else Reading.Ending(before.inside - 1, before.by, end)
            if (reading.compareAndSet(before, after)) return
        }
    }
}

/** A control: the second close leaves the giving back to the first, and returns before it is done. */
class OnlyTheFirstGivesBack : EndOfReadingModel() {
    override fun abandon(what: UnreadMessages.End.GivenBack) {
        val ending = Reading.Ending(1, what, UnreadMessages.End.AllRead)
        if (reading.compareAndSet(Reading.GoesOn, ending)) reading.set(Reading.Over(drain(what)))
    }
}

/** A control: both give back, and the first says what it found itself. */
class TheFirstDecidesAlone : EndOfReadingModel() {
    override fun abandon(what: UnreadMessages.End.GivenBack) {
        val ending = Reading.Ending(1, what, UnreadMessages.End.AllRead)
        val isFirst = reading.compareAndSet(Reading.GoesOn, ending)
        val found = drain(what)
        if (isFirst) reading.set(Reading.Over(found))
    }
}

/** A control: a reader takes the last message between the look and the deed. */
class DecidesBeforeItLooks : EndOfReadingModel() {
    override fun abandon(what: UnreadMessages.End.GivenBack) {
        val end = if (isOver) UnreadMessages.End.AllRead else what
        reading.compareAndSet(Reading.GoesOn, Reading.Over(end))
        drain(what)
    }
}

class EndOfReadingLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                initial { actor(EndOfReadingModel::noMore) }
                parallel {
                    thread { actor(EndOfReadingModel::read) }
                    thread { actor(EndOfReadingModel::closeTheChannel) }
                }
                post { actor(EndOfReadingModel::readAgain) }
            }.addCustomScenario {
                initial { actor(EndOfReadingModel::noMore) }
                parallel {
                    thread { actor(EndOfReadingModel::read) }
                    thread { actor(EndOfReadingModel::closeTheChannel) }
                    thread { actor(EndOfReadingModel::closeTheConnection) }
                }
                post { actor(EndOfReadingModel::readAgain) }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(EndOfReadingModel::add)
                        actor(EndOfReadingModel::noMore)
                    }
                    thread { actor(EndOfReadingModel::closeTheChannel) }
                    thread { actor(EndOfReadingModel::closeTheConnection) }
                }
                post { actor(EndOfReadingModel::readAgain) }
            }.addCustomScenario {
                parallel {
                    thread { actor(EndOfReadingModel::read) }
                    thread {
                        actor(EndOfReadingModel::add)
                        actor(EndOfReadingModel::noMore)
                        actor(EndOfReadingModel::closeTheChannel)
                    }
                    thread { actor(EndOfReadingModel::closeTheConnection) }
                }
                post { actor(EndOfReadingModel::readAgain) }
            }.invocationsPerIteration(5_000)

    private fun fails(
        model: Class<out EndOfReadingModel>,
        why: String,
    ) {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(model) }
        assertContains(failure.message.orEmpty(), why)
    }

    @Test
    fun whenAnyCloseReturnsAllIsGivenBackAndEveryReaderHearsTheSame() = options().check(TheLastOneOutDecides::class.java)

    @Test
    fun aSecondCloseThatOnlyReturnsIsWrong() = fails(OnlyTheFirstGivesBack::class.java, "a close returned with messages unread")

    @Test
    fun aFirstCloseThatDecidesAloneIsWrong() = fails(TheFirstDecidesAlone::class.java, "it was told what did not happen")

    @Test
    fun aDecisionBeforeTheLookIsWrong() = fails(DecidesBeforeItLooks::class.java, "it was told what did not happen")
}

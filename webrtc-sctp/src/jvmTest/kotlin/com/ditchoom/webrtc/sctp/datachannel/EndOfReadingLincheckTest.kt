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
 * The last message is there and none will come. A reader reads to the end while the application closes the channel, and its connection. Whatever the
 * order, every reader hears the same, and that this was all exactly when nothing was given back.
 *
 * The steps are those of [UnreadMessages], written out: the checker switches threads between them, and hardly ever inside the class itself.
 */
abstract class EndOfReadingModel {
    /** What the reading ended as. A reader that finds it undecided waits, here until everybody is done. */
    internal class Over(
        decided: List<UnreadMessages.End>,
    ) {
        val end = AtomicReference(decided)
    }

    private val unread = AtomicInteger(1)
    private val read = AtomicInteger()
    private val givenBack = AtomicInteger()
    private val told = List(2) { AtomicReference(emptyList<Over>()) }
    internal val reading = AtomicReference(emptyList<Over>())

    internal val isOver: Boolean get() = unread.get() == 0

    internal fun giveBackOne(): Boolean = take().also { if (it) givenBack.incrementAndGet() }

    private fun take() = unread.compareAndSet(1, 0)

    /** The first one stands. */
    internal fun over(over: Over): Boolean {
        val before = reading.get()
        return before.isEmpty() && reading.compareAndSet(before, listOf(over))
    }

    private fun readToTheEnd(me: Int) {
        while (take()) read.incrementAndGet()
        over(Over(listOf(UnreadMessages.End.AllRead)))
        told[me].set(reading.get())
    }

    internal abstract fun abandon(what: UnreadMessages.End.GivenBack)

    @Operation(runOnce = true)
    fun read() = readToTheEnd(0)

    @Operation(runOnce = true)
    fun readAgain() = readToTheEnd(1)

    @Operation(runOnce = true)
    fun closeTheChannel() = abandon(UnreadMessages.End.GivenBack.Channel)

    @Operation(runOnce = true)
    fun closeTheConnection() = abandon(UnreadMessages.End.GivenBack.Connection)

    @Validate
    fun whatWasToldIsWhatHappened() {
        val answers =
            told.map {
                it
                    .get()
                    .single()
                    .end
                    .get()
            }
        check(answers.all { it.size == 1 }) { "a reader waits for ever" }
        check(answers.distinct().size == 1) { "the answer changed" }
        check(read.get() + givenBack.get() == 1) { "the message was lost" }
        check((answers.first().single() == UnreadMessages.End.AllRead) == (givenBack.get() == 0)) { "it was told what did not happen" }
    }
}

class DecidesWhenItHasLooked : EndOfReadingModel() {
    override fun abandon(what: UnreadMessages.End.GivenBack) {
        val over = Over(emptyList())
        if (!over(over)) return
        var end: UnreadMessages.End = UnreadMessages.End.AllRead
        while (giveBackOne()) end = what
        over.end.set(listOf(end))
    }
}

/** The control: a reader takes the message between the look and the deed. */
class DecidesBeforeItLooks : EndOfReadingModel() {
    override fun abandon(what: UnreadMessages.End.GivenBack) {
        over(Over(listOf(if (isOver) UnreadMessages.End.AllRead else what)))
        while (giveBackOne()) Unit
    }
}

class EndOfReadingLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread { actor(EndOfReadingModel::read) }
                    thread { actor(EndOfReadingModel::closeTheChannel) }
                }
                post { actor(EndOfReadingModel::readAgain) }
            }.addCustomScenario {
                parallel {
                    thread { actor(EndOfReadingModel::read) }
                    thread { actor(EndOfReadingModel::closeTheChannel) }
                    thread { actor(EndOfReadingModel::closeTheConnection) }
                }
                post { actor(EndOfReadingModel::readAgain) }
            }.invocationsPerIteration(5_000)

    @Test
    fun everyReaderHearsTheSameAndWhatHappened() = options().check(DecidesWhenItHasLooked::class.java)

    @Test
    fun aDecisionBeforeTheLookIsWrong() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(DecidesBeforeItLooks::class.java) }
        assertContains(failure.message.orEmpty(), "it was told what did not happen")
    }
}

package com.ditchoom.webrtc.sctp.datachannel

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * The loop delivers, two readers wait, and somebody cancels one of them or closes the channel. A message has one end: a reader's block, the memory it
 * came from, or its place for the next reader. The readers run where they are resumed, so the model checker orders each of their steps.
 */
abstract class UnreadModel {
    private val delivered = AtomicInteger()
    private val handedOver = AtomicInteger()
    private val givenBack = AtomicInteger()
    private val stillThere = AtomicInteger()
    private val saidToBeAll = AtomicInteger()

    internal fun giveBack() {
        givenBack.incrementAndGet()
    }

    /** Whether it says that this was all there was. */
    internal abstract suspend fun read(block: suspend (Int) -> Unit): Boolean

    internal abstract fun add(message: Int)

    internal abstract fun noMore()

    internal abstract fun abandon(what: UnreadMessages.End.GivenBack)

    /** Whether nothing is unread and nothing ever will be. */
    internal abstract val isOver: Boolean

    private val unreadAfterAClose = AtomicInteger()

    private fun closeAs(what: UnreadMessages.End.GivenBack) {
        abandon(what)
        if (!isOver) unreadAfterAClose.set(1)
    }

    private fun reader(block: suspend () -> Unit): Job =
        CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            if (read { block() }) saidToBeAll.set(1)
        }

    private val readers = arrayOfNulls<Job>(2)
    private var overlooked = 0
    private val busy = List(2) { AtomicInteger() }

    /** An application may stay in the block of its first message. */
    private fun waits(me: Int) {
        readers[me] =
            reader {
                busy[me].set(1)
                handedOver.incrementAndGet()
                awaitCancellation()
            }
    }

    @Operation(runOnce = true)
    fun oneWaits() = waits(0)

    @Operation(runOnce = true)
    fun anotherWaits() = waits(1)

    @Operation
    fun deliver() {
        delivered.incrementAndGet()
        add(1)
    }

    @Operation(runOnce = true)
    fun cancelOne() = readers[0]?.cancel() ?: Unit

    @Operation(runOnce = true)
    fun close() = closeAs(UnreadMessages.End.GivenBack.Channel)

    @Operation(runOnce = true)
    fun closeTheConnection() = closeAs(UnreadMessages.End.GivenBack.Connection)

    @Operation(runOnce = true)
    fun end() = noMore()

    /** After everything else: what the next reader gets. */
    @Operation(runOnce = true)
    fun nextReader() {
        overlooked = readers.indices.count { readers[it]?.isActive == true && busy[it].get() == 0 }
        reader { stillThere.incrementAndGet() }.cancel()
    }

    @Validate
    fun everyMessageHasOneEnd() {
        val ends = handedOver.get() + givenBack.get() + stillThere.get()
        check(unreadAfterAClose.get() == 0) { "a close returned with messages unread" }
        check(ends == delivered.get()) { "a message was lost: ${delivered.get()} came, and $ends have an end" }
        check(!(stillThere.get() > 0 && overlooked > 0)) { "a message waits, and so does a reader" }
        check(!(saidToBeAll.get() == 1 && givenBack.get() > 0)) { "said to be all, and some was given back" }
    }
}

class HonestUnread : UnreadModel() {
    private val messages = UnreadMessages<Int> { giveBack() }

    override suspend fun read(block: suspend (Int) -> Unit) = messages.each(block) == UnreadMessages.End.AllRead

    override fun add(message: Int) = messages.add(message)

    override fun noMore() = messages.noMore()

    override fun abandon(what: UnreadMessages.End.GivenBack) = messages.abandon(what)

    override val isOver get() = messages.isOver
}

/** A flow over a channel of messages, which seems the same: the control that must fail. */
class FlowOverAChannel : UnreadModel() {
    private val messages = Channel<Int>(Channel.UNLIMITED)

    override suspend fun read(block: suspend (Int) -> Unit): Boolean {
        flow { for (message in messages) emit(message) }.collect { block(it) }
        return false
    }

    override fun add(message: Int) {
        if (messages.trySend(message).isFailure) giveBack()
    }

    override fun noMore() {
        messages.close()
    }

    @OptIn(DelicateCoroutinesApi::class)
    override val isOver get() = messages.isClosedForReceive

    override fun abandon(what: UnreadMessages.End.GivenBack) {
        messages.close()
        while (messages.tryReceive().isSuccess) giveBack()
    }
}

class UnreadMessagesLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                initial {
                    actor(UnreadModel::oneWaits)
                    actor(UnreadModel::anotherWaits)
                }
                parallel {
                    thread { actor(UnreadModel::deliver) }
                    thread { actor(UnreadModel::cancelOne) }
                }
                post { actor(UnreadModel::nextReader) }
            }.addCustomScenario {
                initial {
                    actor(UnreadModel::oneWaits)
                    actor(UnreadModel::anotherWaits)
                }
                parallel {
                    thread {
                        actor(UnreadModel::deliver)
                        actor(UnreadModel::deliver)
                    }
                    thread {
                        actor(UnreadModel::cancelOne)
                        actor(UnreadModel::close)
                    }
                }
                post { actor(UnreadModel::nextReader) }
            }.addCustomScenario {
                initial {
                    actor(UnreadModel::deliver)
                    actor(UnreadModel::deliver)
                }
                parallel {
                    thread {
                        actor(UnreadModel::deliver)
                        actor(UnreadModel::end)
                    }
                    thread { actor(UnreadModel::close) }
                    thread { actor(UnreadModel::closeTheConnection) }
                }
                post { actor(UnreadModel::nextReader) }
            }.invocationsPerIteration(1_000)

    /** Both have looked and found nothing, and two messages come before they wait. That order is rare among all there are. */
    private fun beginningToWait() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(UnreadModel::deliver)
                        actor(UnreadModel::deliver)
                    }
                    thread { actor(UnreadModel::oneWaits) }
                    thread { actor(UnreadModel::anotherWaits) }
                }
                post { actor(UnreadModel::nextReader) }
            }.invocationsPerIteration(4_000)

    @Test
    fun aReaderThatBeginsToWaitIsNotForgotten() = beginningToWait().check(HonestUnread::class.java)

    @Test
    fun everyMessageHasOneEndAndNoReaderIsForgotten() = options().check(HonestUnread::class.java)

    @Test
    fun aFlowOverAChannelLosesTheOneThatWasOnItsWay() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(FlowOverAChannel::class.java) }
        assertContains(failure.message.orEmpty(), "a message was lost")
    }
}

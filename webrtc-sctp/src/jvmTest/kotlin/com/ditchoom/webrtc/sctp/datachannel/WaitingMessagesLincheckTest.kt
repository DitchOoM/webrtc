package com.ditchoom.webrtc.sctp.datachannel

import kotlinx.coroutines.channels.Channel
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * One sender on a channel that is not open, who may give up; the loop, which takes what waits when the channel gets its stream; and the application,
 * which closes the channel. The steps are those of [WaitingMessages]; the queue is of the same kind and [MessageClaim] is the real one.
 */
abstract class WaitingModel {
    internal val queue = Channel<MessageClaim>(Channel.UNLIMITED)
    internal val claim = MessageClaim()
    private val refused = AtomicInteger()
    private val gaveUp = AtomicInteger()
    private val sent = AtomicInteger()
    private val ended = AtomicInteger()
    private val offered = AtomicInteger()

    internal abstract fun stopTaking()

    @Operation(runOnce = true)
    fun offer() {
        if (queue.trySend(claim).isFailure) refused.incrementAndGet()
        offered.set(1)
    }

    /** After [offer], on the same thread: the caller is cancelled. */
    @Operation(runOnce = true)
    fun giveUp() {
        if (refused.get() == 0 && claim.withdraw()) gaveUp.incrementAndGet()
    }

    /** On the loop: the channel has its stream. */
    @Operation(runOnce = true)
    fun handOver() {
        stopTaking()
        while (true) if ((queue.tryReceive().getOrNull() ?: break).take()) sent.incrementAndGet()
        over.set(1)
    }

    /** On the application's thread: the channel is closed. */
    @Operation(runOnce = true)
    fun end() {
        stopTaking()
        while (queue.tryReceive().getOrNull() != null) ended.incrementAndGet()
        over.set(1)
    }

    private val over = AtomicInteger()

    @Validate
    fun theSenderHearsOneThing() {
        check(sent.get() == 0 || gaveUp.get() == 0) { "sent, and said not to be" }
        val answered = refused.get() + sent.get() + ended.get() + gaveUp.get() > 0
        check(answered || offered.get() == 0 || over.get() == 0) { "the sender waits for ever" }
    }
}

class ClosesTheQueue : WaitingModel() {
    override fun stopTaking() {
        queue.close()
    }
}

/** The control: a message that comes a moment later finds a queue nobody looks into any more. */
class LeavesTheQueueOpen : WaitingModel() {
    override fun stopTaking() = Unit
}

class WaitingMessagesLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(WaitingModel::offer)
                        actor(WaitingModel::giveUp)
                    }
                    thread { actor(WaitingModel::handOver) }
                    thread { actor(WaitingModel::end) }
                }
            }.addCustomScenario {
                parallel {
                    thread { actor(WaitingModel::offer) }
                    thread { actor(WaitingModel::handOver) }
                }
            }

    @Test
    fun everySenderIsAnsweredOnceAndTruly() = options().check(ClosesTheQueue::class.java)

    @Test
    fun aQueueThatStaysOpenLeavesASenderWaiting() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(LeavesTheQueueOpen::class.java) }
        assertContains(failure.message.orEmpty(), "waits for ever")
    }
}

package com.ditchoom.webrtc.sctp.datachannel

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * One sender, and a loop whose path is lost and may come back. The queue is the machine's inbox and the steps are those of
 * `DataChannelMachine.send`, `stall`, `resume` and of a turn; [Stall] and [MessageClaim] are the real ones.
 */
abstract class StallModel {
    private class Lost : Exception()

    internal val stall = Stall()
    internal val claim = MessageClaim()
    internal val queue = ConcurrentLinkedQueue<MessageClaim>()
    private val offered = AtomicInteger()
    private val thrown = AtomicInteger()
    private val failed = AtomicInteger()
    private val sent = AtomicInteger()
    private val stalled = AtomicInteger()

    internal abstract fun offerAndLook()

    @Operation(runOnce = true)
    fun sender() {
        try {
            offerAndLook()
        } catch (_: Lost) {
            thrown.incrementAndGet()
        }
        offered.set(1)
    }

    /** On the loop. */
    @Operation(runOnce = true)
    fun lose() {
        stall.begin(Lost())
        stalled.set(1)
        while (queue.poll() != null) failed.incrementAndGet()
    }

    /** On the loop, after [lose]: the path is back, and a turn sends what is in the queue. */
    @Operation(runOnce = true)
    fun comeBack() {
        stall.end()
        stalled.set(0)
        while (true) if ((queue.poll() ?: return).take()) sent.incrementAndGet()
    }

    @Validate
    fun theSenderKnows() {
        val saidNotSent = thrown.get() + failed.get() > 0
        check(!(saidNotSent && sent.get() > 0)) { "sent, and said not to be" }
        // Nothing turns the loop while it is stalled; without a stall the next turn takes the message out of the queue.
        val nobodyAnswers = offered.get() == 1 && !saidNotSent && sent.get() == 0 && (stalled.get() == 1 || queue.isEmpty())
        check(!nobodyAnswers) { "the sender waits for ever" }
    }
}

class OffersThenLooks : StallModel() {
    override fun offerAndLook() {
        queue.add(claim)
        stall.turnAway(claim)
    }
}

/** The order that seems as good: the control that must fail. */
class LooksThenOffers : StallModel() {
    override fun offerAndLook() {
        stall.turnAway(claim)
        queue.add(claim)
    }
}

/** Throws whatever the loop has done with the message: the other control. */
class LooksWithoutTheClaim : StallModel() {
    override fun offerAndLook() {
        queue.add(claim)
        stall.turnAway(MessageClaim())
    }
}

class StallLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread { actor(StallModel::sender) }
                    thread { actor(StallModel::lose) }
                }
            }.addCustomScenario {
                parallel {
                    thread { actor(StallModel::sender) }
                    thread {
                        actor(StallModel::lose)
                        actor(StallModel::comeBack)
                    }
                }
            }

    @Test
    fun everySenderIsAnsweredOnceAndTruly() = options().check(OffersThenLooks::class.java)

    @Test
    fun lookingFirstLeavesASenderWaiting() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(LooksThenOffers::class.java) }
        assertContains(failure.message.orEmpty(), "waits for ever")
    }

    @Test
    fun withoutTheClaimASentMessageIsSaidNotToBe() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(LooksWithoutTheClaim::class.java) }
        assertContains(failure.message.orEmpty(), "sent, and said not to be")
    }
}

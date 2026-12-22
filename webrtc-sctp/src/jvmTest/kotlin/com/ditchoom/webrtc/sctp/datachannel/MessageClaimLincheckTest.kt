package com.ditchoom.webrtc.sctp.datachannel

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * One message, its sender and the loop. The loop reads the message if it may; the sender, cancelled, frees the message if the loop may not
 * read it any more. Never both.
 */
abstract class MessageClaimModel {
    private val read = AtomicInteger()
    private val freed = AtomicInteger()

    internal abstract fun take(): Boolean

    internal abstract fun withdraw(): Boolean

    @Operation(runOnce = true)
    fun loop() {
        if (take()) read.incrementAndGet()
    }

    @Operation(runOnce = true)
    fun cancelledSender() {
        if (withdraw()) freed.incrementAndGet()
    }

    @Validate
    fun oneOfThem() = check(read.get() + freed.get() <= 1) { "read after it was freed" }
}

class HonestClaim : MessageClaimModel() {
    private val claim = MessageClaim()

    override fun take() = claim.take()

    override fun withdraw() = claim.withdraw()
}

/** Looks, and then says so: the control that must fail. */
class LooksThenSets : MessageClaimModel() {
    private val held = AtomicBoolean()

    override fun take() = !held.get().also { held.set(true) }

    override fun withdraw() = !held.get().also { held.set(true) }
}

class MessageClaimLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(0)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread { actor(MessageClaimModel::loop) }
                    thread { actor(MessageClaimModel::cancelledSender) }
                }
            }

    @Test
    fun aMessageIsReadOrFreedAndNeverBoth() = options().check(HonestClaim::class.java)

    @Test
    fun aClaimThatLooksThenSetsLetsBoth() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(LooksThenSets::class.java) }
        assertContains(failure.message.orEmpty(), "read after it was freed")
    }
}

package com.ditchoom.webrtc.ice

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** The gate as [WakeGateModel] drives it. */
internal interface Gate {
    fun wake()

    fun arm(): Boolean

    fun disarm()

    fun close()
}

/**
 * [WakeGate] as a loop uses it. Any thread posts work and wakes; one thread turns the loop: it looks at the work, arms, and then
 * sleeps on a token as a selector or a pipe does (a signal is kept until the sleeper takes it). Checked when all is still:
 * no loop sleeps on work it has not seen without a token to end the sleep, what signalling uses is released once when the gate is
 * closed, and nothing signals after that.
 *
 * Two controls must fail, one per check, or the check has stopped reaching what it guards.
 */
abstract class WakeGateModel {
    private val posted = AtomicInteger()
    private val token = AtomicBoolean()
    private val released = AtomicInteger()
    private val signalledLate = AtomicBoolean()

    // The loop's own.
    private var seen = 0
    private var asleep = false
    private var closed = false

    private val sleeper =
        object : Wakeable {
            override fun signal() {
                if (released.get() != 0) signalledLate.set(true)
                token.set(true)
            }

            override fun release() {
                released.incrementAndGet()
            }
        }

    private val gate = gate(sleeper)

    internal abstract fun gate(sleeper: Wakeable): Gate

    @Operation
    fun postAndWake() {
        posted.incrementAndGet()
        gate.wake()
    }

    @Operation(nonParallelGroup = "loop")
    fun loopTurn() {
        if (closed) return
        if (asleep) {
            if (!token.getAndSet(false)) return
            gate.disarm()
        }
        seen = posted.get()
        asleep = gate.arm()
    }

    @Operation(nonParallelGroup = "loop", runOnce = true)
    fun close() {
        if (asleep) gate.disarm()
        asleep = false
        closed = true
        gate.close()
    }

    @Validate
    fun nothingStrandedAndReleasedOnce() {
        check(!(asleep && seen != posted.get() && !token.get())) { "stranded: asleep on work it has not seen, and nothing to wake it" }
        check(released.get() == if (closed) 1 else 0) { "released ${released.get()} times, closed=$closed" }
        check(!signalledLate.get()) { "signalled after the release" }
    }
}

class HonestGate : WakeGateModel() {
    override fun gate(sleeper: Wakeable): Gate =
        object : Gate {
            private val real = WakeGate(sleeper)

            override fun wake() = real.wake()

            override fun arm() = real.arm()

            override fun disarm() = real.disarm()

            override fun close() = real.close()
        }
}

/** Looks whether a wake came, and then says that it sleeps: a wake in between is lost. */
class ArmLooksThenSets : WakeGateModel() {
    override fun gate(sleeper: Wakeable): Gate = TwoFlags(sleeper)
}

/** Releases when it closes, whoever is still signalling. */
class CloseReleasesAtOnce : WakeGateModel() {
    override fun gate(sleeper: Wakeable): Gate =
        object : Gate {
            private val shut = AtomicBoolean()

            override fun wake() {
                if (!shut.get()) sleeper.signal()
            }

            override fun arm(): Boolean = true

            override fun disarm() = Unit

            override fun close() {
                shut.set(true)
                sleeper.release()
            }
        }
}

private class TwoFlags(
    private val sleeper: Wakeable,
) : Gate {
    private val parked = AtomicBoolean()
    private val woken = AtomicBoolean()

    override fun wake() {
        woken.set(true)
        if (parked.get()) sleeper.signal()
    }

    override fun arm(): Boolean {
        if (woken.getAndSet(false)) return false
        parked.set(true)
        return true
    }

    override fun disarm() {
        parked.set(false)
        woken.set(false)
    }

    override fun close() = sleeper.release()
}

class WakeGateLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(30)
            .invocationsPerIteration(2_000)
            .threads(3)
            .actorsPerThread(3)
            .minimizeFailedScenario(false)
            .addCustomScenario {
                parallel {
                    thread {
                        actor(WakeGateModel::loopTurn)
                        actor(WakeGateModel::loopTurn)
                        actor(WakeGateModel::loopTurn)
                    }
                    thread {
                        actor(WakeGateModel::postAndWake)
                        actor(WakeGateModel::postAndWake)
                    }
                    thread { actor(WakeGateModel::postAndWake) }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(WakeGateModel::loopTurn)
                        actor(WakeGateModel::close)
                    }
                    thread { actor(WakeGateModel::postAndWake) }
                    thread { actor(WakeGateModel::postAndWake) }
                }
            }

    @Test
    fun noWakeIsLostAndTheReleaseIsTheLastThing() = options().check(HonestGate::class.java)

    @Test
    fun aGateThatLooksThenSetsStrandsItsLoop() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ArmLooksThenSets::class.java) }
        assertContains(failure.message.orEmpty(), "stranded")
    }

    @Test
    fun aGateThatReleasesAtOnceIsSignalledAfterwards() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(CloseReleasesAtOnce::class.java) }
        assertContains(failure.message.orEmpty(), "signalled after the release")
    }
}

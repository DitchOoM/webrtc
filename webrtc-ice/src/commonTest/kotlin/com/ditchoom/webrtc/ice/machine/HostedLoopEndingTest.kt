package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.HostedLoop
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.Driven
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopEnding
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.ice.driveDatagrams
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How a machine that its network turns says goodbye, whatever its scope's own thread is doing. */
class HostedLoopEndingTest {
    /** Writes down what it is told, and does [doing] at that point. */
    private class Ending(
        private val test: TestScope,
        private val over: () -> Boolean,
        private val doing: (String) -> Unit = {},
    ) : LoopEnding {
        val told = ArrayList<String>()

        private fun tell(what: String) {
            told += "$what at ${test.currentTime}"
            doing(what)
        }

        override val budget: Duration get() = 2.seconds

        override fun begin(now: Nanos) = tell("begin")

        override fun isOver(): Boolean = over()

        override fun failed(cause: Throwable) = tell("failed: ${cause.message}")

        override fun closingFailed(cause: Throwable) = tell("closing failed: ${cause.message}")

        override fun release() = tell("release")
    }

    private fun TestScope.loop(
        ending: Ending,
        scope: CoroutineScope = backgroundScope,
    ) = VirtualIceNetwork(BufferFactory.Default) { currentTime * 1_000_000 }.enter().let { parked ->
        val port = HostedLoop(parked as ParkedLoop, backgroundScope, BufferFactory.Default)
        driveDatagrams(scope, port, BufferFactory.Default) {
            Driven(PayloadPeer(PeerKey.v4(9, 0xC0000201L), PeerKey.v4(9, 0xC0000202L)), ending)
        }
    }

    @Test
    fun aGoodbyeThatIsNeverOverEndsWithItsBudget() =
        runTest {
            val ending = Ending(this, { false })
            val loop = loop(ending)
            advanceTimeBy(500)
            loop.stop()
            loop.join()
            assertEquals(listOf("begin at 500", "release at 2500"), ending.told)
        }

    @Test
    fun oneThatIsOverEndsAtOnce() =
        runTest {
            val ending = Ending(this, { true })
            val loop = loop(ending)
            advanceTimeBy(500)
            loop.stop()
            loop.join()
            assertEquals(listOf("begin at 500", "release at 500"), ending.told)
        }

    @Test
    fun aGoodbyeThatThrowsIsTheEndOfTheMachineAndTheLastStepIsStillTaken() =
        runTest {
            val ending = Ending(this, { false }) { if (it == "begin") error("no words") }
            val loop = loop(ending)
            runCurrent()
            loop.stop()
            loop.join()
            assertEquals(listOf("begin at 0", "failed: no words at 0", "release at 0"), ending.told)
        }

    @Test
    fun aLastStepThatThrowsIsToldAndTheScopeStillEnds() =
        runTest {
            val job = Job(backgroundScope.coroutineContext.job)
            val ending = Ending(this, { true }) { if (it == "release") error("stuck") }
            loop(ending, backgroundScope + job)
            runCurrent()
            job.cancel()
            job.join()
            assertEquals(listOf("begin at 0", "release at 0", "closing failed: stuck at 0"), ending.told)
        }

    /** From a command, which is on the machine's own thread. */
    @Test
    fun aLoopThatIsStoppedFromItsOwnThreadEnds() =
        runTest {
            val ending = Ending(this, { true })
            val loop = loop(ending)
            loop.post(LoopCommand { _, _ -> loop.stop() })
            loop.join()
            assertEquals(listOf("begin at 0", "release at 0"), ending.told)
        }

    /** As a main thread is while it waits for the loop's end. */
    @Test
    fun theGoodbyeWaitsForNoThreadOfTheScope() =
        runTest {
            val held = ArrayList<Runnable>()
            val busy =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        held += block
                    }
                }
            val job = Job(backgroundScope.coroutineContext.job)
            val ending = Ending(this, { true })
            val loop = loop(ending, CoroutineScope(job + busy))
            runCurrent()
            assertFalse("release at 0" in ending.told)
            loop.stop()
            loop.join()
            assertEquals(listOf("begin at 0", "release at 0"), ending.told)
            assertTrue(held.isEmpty(), "nothing was asked of the scope's thread")
        }
}

@file:OptIn(InternalIceApi::class, InternalLinkLoopApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.Driven
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.InternalIceApi
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopEnding
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.ice.driveDatagrams
import com.ditchoom.webrtc.ice.transportAddressOrNull
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The end of a loop is complete whatever throws on the way: each step below throws once, alone and all together. */
class LoopClosesCompletelyTest {
    private enum class Step { LinkClose, Release, Answer, NetworkClose, Failed }

    private val at = checkNotNull(transportAddressOrNull("192.0.2.1", 4000))

    private class ThrowingLink(
        private val inner: DatagramLink,
        private val throws: Boolean,
    ) : DatagramLink by inner {
        override fun close(): LinkClosed {
            val closed = inner.close()
            if (throws) error("link")
            return closed
        }
    }

    @Test
    fun whoeverWaitsForACommandThatThrowsIsToldThatItWillNotBeDone() =
        runTest {
            val network = VirtualIceNetwork(BufferFactory.Default) { currentTime * 1_000_000 }
            val peer = PayloadPeer(at.toPeerKey(), PeerKey.Unknown)
            val loop = driveDatagrams(backgroundScope, network.enter(), BufferFactory.Default) { Driven(peer) }
            var told = 0
            loop.post(
                object : LoopCommand {
                    override fun run(
                        host: DatagramHost,
                        now: Nanos,
                    ) = error("half way")

                    override fun ended() {
                        told++
                    }
                },
            )
            loop.join()
            assertEquals(1, told)
        }

    private suspend fun TestScope.endWith(steps: Set<Step>) {
        val network = VirtualIceNetwork(BufferFactory.Default) { currentTime * 1_000_000 }
        val port = network.enter() as ParkedLoop
        var networkClosed = 0
        val throwingPort =
            object : ParkedLoop by port {
                override fun close() {
                    port.close()
                    networkClosed++
                    if (Step.NetworkClose in steps) error("network")
                }
            }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
        val heard = ArrayList<String>()
        val answered = ArrayList<Int>()
        lateinit var loop: DatagramLoop

        fun waiter(number: Int) =
            object : LoopCommand {
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) = error("the loop is over")

                override fun ended() {
                    answered += number
                    if (Step.Answer in steps && number == 1) error("answer")
                }
            }
        loop =
            driveDatagrams(scope, throwingPort, BufferFactory.Default) {
                Driven(
                    PayloadPeer(PeerKey.v4(1, 1), PeerKey.v4(2, 2)),
                    object : LoopEnding by LoopEnding.AtOnce {
                        override fun closingFailed(cause: Throwable) {
                            heard += "failed ${cause.message}"
                            if (Step.Failed in steps) error("failed")
                        }

                        override fun release() {
                            heard += "released"
                            // Posted when no turn will run it any more.
                            for (number in 1..3) loop.post(waiter(number))
                            if (Step.Release in steps) error("release")
                        }
                    },
                )
            }
        loop.post(
            LoopCommand { host, _ ->
                host.add(
                    at.toPeerKey(),
                    ThrowingLink(
                        (port.open(at, EndFragmentation.Allowed) as EndOpened.Opened).link,
                        Step.LinkClose in steps,
                    ),
                )
            },
        )
        testScheduler.runCurrent()
        loop.stop()
        loop.join()
        assertEquals(listOf(1, 2, 3), answered, "$steps: whoever waits is answered")
        assertEquals(1, heard.count { it == "released" }, "$steps: $heard")
        assertEquals(1, networkClosed, "$steps")
        val told = heard.filter { it.startsWith("failed") }.toSet()
        val throwing = steps - Step.Failed
        if (Step.Failed !in steps) {
            val names = mapOf(Step.LinkClose to "link", Step.Release to "release", Step.Answer to "answer", Step.NetworkClose to "network")
            assertEquals(throwing.map { "failed ${names.getValue(it)}" }.toSet(), told, "$steps: each is told")
        }
        assertTrue(scope.coroutineContext.job.isActive, "$steps: the application's scope is not cancelled")
        scope.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun whateverThrowsEveryWaiterIsAnsweredAndTheScopeGoesOn() =
        runTest {
            for (step in Step.entries) endWith(setOf(step))
            endWith(emptySet())
            endWith(Step.entries.toSet())
            endWith(Step.entries.toSet() - Step.Failed)
        }

    /** What cannot be built leaves nothing behind, and whoever asked for it hears why. */
    @Test
    fun aMachineThatCannotBeBuiltClosesItsNetwork() =
        runTest {
            val network = VirtualIceNetwork(BufferFactory.Default) { currentTime * 1_000_000 }
            val port = network.enter() as ParkedLoop
            var closed = 0
            val counting =
                object : ParkedLoop by port {
                    override fun close() {
                        closed++
                        port.close()
                    }
                }
            assertFailsWith<IllegalStateException> { driveDatagrams(this, counting, BufferFactory.Default) { error("no machine") } }
            assertEquals(1, closed)
        }
}

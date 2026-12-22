package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.webrtc.stun.StunServerMachine
import com.sun.management.ThreadMXBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Every message and every credit of a data channel wakes the loop, so a wake that is on its way already must cost the caller no memory. */
class WakeAllocatesNothingTest {
    @Test
    fun tenThousandWakesOfABusyLoop() =
        runBlocking(Dispatchers.Default) {
            val network = UdpIceNetwork(BufferFactory.Default)
            withTimeout(60.seconds) {
                val loop = driveDatagrams(this, network.enter(), BufferFactory.Default) { Driven(StunServerMachine()) }
                val held = CountDownLatch(1)
                val go = CountDownLatch(1)
                loop.post(
                    LoopCommand { _, _ ->
                        held.countDown()
                        go.await()
                    },
                )
                held.await()
                val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
                repeat(WAKES) { loop.wake() } // whatever is loaded or compiled once
                val before = threads.currentThreadAllocatedBytes
                repeat(WAKES) { loop.wake() }
                val allocated = threads.currentThreadAllocatedBytes - before
                go.countDown()
                loop.stop()
                loop.join()
                assertTrue(allocated < WAKES, "$allocated bytes for $WAKES wakes")
            }
            network.close()
        }

    private companion object {
        const val WAKES = 10_000
    }
}

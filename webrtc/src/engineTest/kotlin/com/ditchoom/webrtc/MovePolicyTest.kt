package com.ditchoom.webrtc

import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** When a restart is asked for to follow the system to another network, and how often. */
class MovePolicyTest {
    private class World(
        test: TestScope,
    ) {
        var wanted = true
        val asked = ArrayList<Long>()
        val policy = MovePolicy(now = { Nanos(test.currentTime * 1_000_000) }, wanted = { wanted }, ask = { asked += test.currentTime })

        init {
            test.backgroundScope.launch { policy.run() }
        }
    }

    @Test
    fun theFirstIsAtOnceAndEachNextOneWaitsTwiceAsLong() =
        runTest {
            val world = World(this)
            repeat(700) {
                world.policy.look()
                delay(100)
            }
            assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L, 31_000L, 61_000L), world.asked)
        }

    /** The network is back where it was when the pause is over. */
    @Test
    fun whatIsNotWantedAnyMoreIsNotAskedFor() =
        runTest {
            val world = World(this)
            world.policy.look()
            delay(300)
            world.policy.look()
            delay(300)
            world.wanted = false
            delay(60_000)
            assertEquals(listOf(0L), world.asked)
        }

    @Test
    fun afterAQuietTimeItIsAtOnceAgain() =
        runTest {
            val world = World(this)
            repeat(20) {
                world.policy.look()
                delay(100)
            }
            delay(40_000)
            val at = currentTime
            world.asked.clear()
            repeat(12) {
                world.policy.look()
                delay(100)
            }
            assertEquals(listOf(at, at + 1_000), world.asked)
        }
}

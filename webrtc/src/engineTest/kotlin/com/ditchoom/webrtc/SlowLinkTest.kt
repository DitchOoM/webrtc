package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Mobile networks that are slow and lose much, but work. The data's timer runs out on them again and again, and each time the pair is asked. That may
 * cost some checks and must not cost a restart. Virtual time and seeded sources, so the counts are exact.
 */
class SlowLinkTest {
    private class Link(
        val name: String,
        val delay: LongRange,
        val lostOfThousand: Int,
        /** Every ten seconds nothing moves for so long, and then all of it at once. */
        val stalls: Long = 0,
    )

    private class Cost(
        val phonesChecks: Int,
        val peersChecks: Int,
        val restarts: Int,
    ) {
        override fun toString() = "Cost($phonesChecks, $peersChecks, $restarts)"
    }

    private fun twoMinutesOn(link: Link): Cost {
        lateinit var cost: Cost
        runTest {
            val world = RoamWorld(this)
            world.connected()
            val random = Random(7)
            val begins = currentTime
            world.net.net.dropRule =
                VirtualDatagramNet.DropRule { _, _, _ ->
                    val into = (currentTime - begins) % 10_000
                    val stalled = maxOf(0, link.stalls - into)
                    world.net.net.latencyNanos = (stalled + random.nextLong(link.delay.first, link.delay.last + 1)) * 1_000_000
                    random.nextInt(1_000) < link.lostOfThousand
                }
            world.checks.clear()
            delay(120_000)
            cost = Cost(world.checks.getValue(MOBILE), world.checks.getValue(BOB), world.phone.asked.size + world.peer.asked.size)
            world.nothingLostOrTwice()
        }
        return cost
    }

    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeft() {
        val costs =
            listOf(
                Link("a good one", 20L..30L, 0),
                Link("slow", 400L..900L, 0),
                Link("losing one in ten", 60L..200L, 100),
                Link("slow and losing one in ten", 400L..900L, 100),
                Link("very slow, losing one in five", 800L..1_500L, 200),
                Link("stopping for two seconds in ten", 60L..200L, 20, stalls = 2_000),
                Link("stopping for three and a half seconds in ten", 60L..200L, 20, stalls = 3_500),
            ).map { "${it.name}: ${twoMinutesOn(it)}" }
        assertEquals(COSTS, costs)
    }

    private companion object {
        /** Checks of the phone, of the peer, and restarts. When unanswered data was no reason to ask, the last five had 28 to 59 checks a side. */
        val COSTS =
            listOf(
                "a good one: Cost(24, 23, 0)",
                "slow: Cost(27, 26, 0)",
                "losing one in ten: Cost(39, 41, 0)",
                "slow and losing one in ten: Cost(50, 61, 0)",
                "very slow, losing one in five: Cost(80, 68, 0)",
                "stopping for two seconds in ten: Cost(61, 62, 0)",
                "stopping for three and a half seconds in ten: Cost(89, 88, 0)",
            )
    }
}

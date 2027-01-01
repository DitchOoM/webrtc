package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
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
        sessionTest {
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

    private val links =
        listOf(
            Link("a good one", 20L..30L, 0),
            Link("slow", 400L..900L, 0),
            Link("losing one in ten", 60L..200L, 100),
            Link("slow and losing one in ten", 400L..900L, 100),
            Link("very slow, losing one in five", 800L..1_500L, 200),
            Link("stopping for two seconds in ten", 60L..200L, 20, stalls = 2_000),
            Link("stopping for three and a half seconds in ten", 60L..200L, 20, stalls = 3_500),
        )

    private fun aSlowLinkIsAskedLittleAndNeverLeft(which: Int) =
        assertEquals(COSTS[which], "${links[which].name}: ${twoMinutesOn(links[which])}")

    // A test for each link: the seven together were more than a slow runner is to be asked for in one.
    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeftAGoodOne() = aSlowLinkIsAskedLittleAndNeverLeft(0)

    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeftASlowOne() = aSlowLinkIsAskedLittleAndNeverLeft(1)

    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeftLosingOneInTen() = aSlowLinkIsAskedLittleAndNeverLeft(2)

    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeftSlowAndLosingOneInTen() = aSlowLinkIsAskedLittleAndNeverLeft(3)

    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeftVerySlowLosingOneInFive() = aSlowLinkIsAskedLittleAndNeverLeft(4)

    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeftStoppingForTwoSecondsInTen() = aSlowLinkIsAskedLittleAndNeverLeft(5)

    @Test
    fun aSlowLinkIsAskedLittleAndNeverLeftStoppingForThreeAndAHalfSecondsInTen() = aSlowLinkIsAskedLittleAndNeverLeft(6)

    @Test
    fun everyLinkHasItsCosts() = assertEquals(COSTS.map { it.substringBefore(": ") }, links.map { it.name })

    private companion object {
        /** Checks of the phone, of the peer, and restarts. When unanswered data was no reason to ask, the last five had 28 to 59 checks a side. */
        val COSTS =
            listOf(
                "a good one: Cost(23, 23, 0)",
                "slow: Cost(26, 27, 0)",
                "losing one in ten: Cost(38, 40, 0)",
                "slow and losing one in ten: Cost(44, 51, 0)",
                "very slow, losing one in five: Cost(72, 74, 0)",
                "stopping for two seconds in ten: Cost(59, 59, 0)",
                "stopping for three and a half seconds in ten: Cost(89, 88, 0)",
            )
    }
}

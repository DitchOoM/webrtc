@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * Two hosts with 24 interfaces each, as a laptop with a VPN, virtual machines and several IPv6 networks has them, and one single
 * pair of addresses between which packets arrive. ICE is there to find it, wherever it stands in the order.
 */
class IceManyInterfacesTest {
    private fun theOnePairThatWorksIsFoundAt(place: Int) {
        val lost = listOf(place).filter { connectsAfter(it, it) == null }
        assertEquals(emptyList(), lost, "of $INTERFACES interfaces a side, these were never tried or came too late")
    }

    // Each place is a test of its own: one after the other they are a long time in one piece on a slow runner.
    @Test
    fun the_one_pair_that_works_is_found_wherever_it_stands_the_first_outside_the_best_hundred() = theOnePairThatWorksIsFoundAt(PLACES[0])

    @Test
    fun the_one_pair_that_works_is_found_wherever_it_stands_the_last() = theOnePairThatWorksIsFoundAt(PLACES[1])

    private fun aPairOfTwoDifferentPlacesIsFoundAt(place: Int) {
        val all = IceConfig(mostPairs = INTERFACES * INTERFACES)
        val lost = listOf(place).filter { connectsAfter(it, INTERFACES - 1 - it, all) == null }
        assertEquals(emptyList(), lost, "of $INTERFACES interfaces a side, these were never tried or came too late")
    }

    /** A hundred pairs are four for each address, so an application with such hosts says how many it wants looked at. */
    @Test
    fun a_pair_of_two_different_places_is_found_where_the_application_allows_so_many_the_first_outside_the_best_hundred() =
        aPairOfTwoDifferentPlacesIsFoundAt(PLACES[0])

    @Test
    fun a_pair_of_two_different_places_is_found_where_the_application_allows_so_many_the_last() =
        aPairOfTwoDifferentPlacesIsFoundAt(PLACES[1])

    private fun address(
        host: Int,
        index: Int,
    ): TransportAddress = literal("10.$host.$index.1", 5000)

    /** The time until both agents are connected, or null if they give up. */
    private fun connectsAfter(
        aliceIndex: Int,
        bobIndex: Int,
        config: IceConfig = IceConfig(),
    ): Duration? {
        val open = setOf(address(1, aliceIndex), address(2, bobIndex))
        val agents = TwoAgents(latency = 10.milliseconds, config) { from, to -> from in open && to in open }
        agents.signal(
            List(INTERFACES) { IceCandidate.host(address(1, it), localPreference = 60_000 - it) },
            List(INTERFACES) { IceCandidate.host(address(2, it), localPreference = 60_000 - it) },
        )
        val met = agents.run(40.seconds) { agents.alice.isConnected && agents.bob.isConnected }
        agents.close()
        return agents.elapsed.takeIf { met }
    }
}

private const val INTERFACES = 24

/** The first place that is not among the best hundred pairs, and the last of all. */
private val PLACES = listOf(10, INTERFACES - 1)

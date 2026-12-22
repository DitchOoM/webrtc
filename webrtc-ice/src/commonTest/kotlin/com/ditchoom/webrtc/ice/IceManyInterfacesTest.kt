@file:OptIn(ExperimentalTime::class, ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.SocketAddress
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
    @Test
    fun the_one_pair_that_works_is_found_wherever_it_stands() {
        val lost = PLACES.filter { connectsAfter(it, it) == null }
        assertEquals(emptyList(), lost, "of $INTERFACES interfaces a side, these were never tried or came too late")
    }

    @Test
    fun a_pair_of_two_different_places_in_the_order_is_found_too() {
        val lost = PLACES.filter { connectsAfter(it, INTERFACES - 1 - it) == null }
        assertEquals(emptyList(), lost, "of $INTERFACES interfaces a side, these were never tried or came too late")
    }

    private fun address(
        host: Int,
        index: Int,
    ): TransportAddress = SocketAddress.ofLiteral("10.$host.$index.1", 5000).toTransportAddress()

    /** The time until both agents are connected, or null if they give up. */
    private fun connectsAfter(
        aliceIndex: Int,
        bobIndex: Int,
    ): Duration? {
        val open = setOf(address(1, aliceIndex), address(2, bobIndex))
        val agents = TwoAgents(latency = 10.milliseconds) { from, to -> from in open && to in open }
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

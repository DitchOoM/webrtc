@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** In which order the pairs of two hosts with many addresses are checked, while nobody answers. */
class IceCheckOrderTest {
    private val start = Instant.fromEpochSeconds(0)

    private class Tried(
        val after: Duration,
        val from: TransportAddress,
        val to: TransportAddress,
    )

    private fun address(
        network: Int,
        rank: Int,
    ) = literal("10.0.$network.$rank", 4000)

    /** The first check of each pair, in order. An address with a lower rank has a higher priority. */
    private fun firstChecks(
        ours: Int,
        theirs: Int,
    ) = firstChecks(hosts(1, ours), hosts(2, theirs))

    private fun hosts(
        network: Int,
        count: Int,
    ) = (1..count).map { IceCandidate.host(address(network, it), localPreference = 65_535 - it) }

    private fun firstChecks(
        ours: List<IceCandidate>,
        theirs: List<IceCandidate>,
    ): List<Tried> {
        val agent = IceAgent(IceRole.Controlling, Random(1), IceConfig(mostPairs = ours.size * theirs.size))
        val peer = IceAgent(IceRole.Controlled, Random(2), IceConfig())
        val tried = LinkedHashMap<Pair<TransportAddress, TransportAddress>, Tried>()
        var now = start

        fun handle(event: IceEvent) {
            for (sent in agent.handle(event, now).filterIsInstance<IceOutput.Transmit>()) {
                tried.getOrPut(sent.fromBase to sent.to) { Tried(now - start, sent.fromBase, sent.to) }
            }
        }
        handle(IceEvent.SetRemoteCredentials(peer.localCredentials))
        for (candidate in ours) handle(IceEvent.AddLocalCandidate(candidate))
        for (candidate in theirs) handle(IceEvent.AddRemoteCandidate(candidate))
        while (tried.size < ours.size * theirs.size) {
            now = checkNotNull(agent.nextDeadline(now)) { "${tried.size} pairs of ${ours.size * theirs.size}" }
            handle(IceEvent.TimerFired)
        }
        agent.close()
        peer.close()
        return tried.values.toList()
    }

    private fun List<Tried>.everyAddressAfter(): Duration {
        val ours = mapTo(HashSet()) { it.from }
        val theirs = mapTo(HashSet()) { it.to }
        return first {
            ours -= it.from
            theirs -= it.to
            ours.isEmpty() && theirs.isEmpty()
        }.after
    }

    @Test
    fun everyAddressHasItsTurnBeforeAnyHasASecondOne() {
        val wrong = ArrayList<String>()
        for ((ours, theirs) in listOf(1 to 1, 8 to 8, 24 to 24, 1 to 24, 3 to 24)) {
            val order = firstChecks(ours, theirs)
            assertEquals(TA * (ours * theirs - 1), order.last().after, "one new check for each interval")
            val every = order.everyAddressAfter()
            if (every != TA * (maxOf(ours, theirs) - 1)) wrong += "$ours to $theirs: every address after $every"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun theBestPairIsFirstAndInEachTurnTheOrderIsByPriority() {
        val order = firstChecks(4, 4)
        assertEquals((1..4).map { address(1, it) to address(2, it) }, order.take(4).map { it.from to it.to })
    }

    /** What needs no relay comes first, and host to relay is a hop less than relay to relay. */
    @Test
    fun relaysAreTriedAfterTheAddressesThatNeedNone() {
        fun relay(network: Int) =
            address(network, 99).let {
                IceCandidate.Relayed(
                    address = it,
                    component = ComponentId.Rtp,
                    transport = IceTransport.Udp,
                    foundation = Foundation.of(CandidateType.Relayed, it.ip(), null, IceTransport.Udp),
                    priority = IceCandidate.computePriority(CandidateType.Relayed, ComponentId.Rtp),
                    relatedAddress = address(network, 1),
                )
            }
        val order = firstChecks(hosts(1, 3) + relay(1), hosts(2, 3) + relay(2))
        val relays = setOf(address(1, 99), address(2, 99))
        assertEquals(listOf(false, false, false, true, true), order.take(5).map { it.from in relays || it.to in relays })
        assertEquals(TA * 4, order.everyAddressAfter())
        assertTrue(order.take(5).none { it.from in relays && it.to in relays })
    }

    private companion object {
        val TA = 50.milliseconds
    }
}

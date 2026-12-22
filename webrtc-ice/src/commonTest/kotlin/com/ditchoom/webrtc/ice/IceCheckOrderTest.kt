@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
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
    ): List<Tried> {
        val agent = IceAgent(IceRole.Controlling, Random(1), IceConfig())
        val peer = IceAgent(IceRole.Controlled, Random(2), IceConfig())
        val tried = LinkedHashMap<Pair<TransportAddress, TransportAddress>, Tried>()
        var now = start

        fun handle(event: IceEvent) {
            for (sent in agent.handle(event, now).filterIsInstance<IceOutput.Transmit>()) {
                tried.getOrPut(sent.fromBase to sent.to) { Tried(now - start, sent.fromBase, sent.to) }
            }
        }
        handle(IceEvent.SetRemoteCredentials(peer.localCredentials))
        for (i in 1..ours) handle(IceEvent.AddLocalCandidate(IceCandidate.host(address(1, i), localPreference = 65_535 - i)))
        for (i in 1..theirs) handle(IceEvent.AddRemoteCandidate(IceCandidate.host(address(2, i), localPreference = 65_535 - i)))
        while (tried.size < ours * theirs) {
            now = checkNotNull(agent.nextDeadline(now)) { "${tried.size} pairs of ${ours * theirs}" }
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

    private companion object {
        val TA = 50.milliseconds
    }
}

@file:OptIn(ExperimentalTime::class, ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * Two links, of which the better one falls silent after some of its datagrams. A nominating check on it takes 39.5 s to give up,
 * and the session only 30 s, so the other link must not wait for that.
 */
class IceSilentPairTest {
    private enum class Dead { BothWays, FromAlice, FromBob }

    private fun address(
        ip: String,
        port: Int,
    ): TransportAddress = SocketAddress.ofLiteral(ip, port).toTransportAddress()

    // Of equal priority, so the higher addresses make the better pair.
    private val a = address("10.0.1.1", 4000)
    private val b = address("10.0.1.2", 5000)
    private val otherA = address("10.0.0.1", 4000)
    private val otherB = address("10.0.0.2", 5000)

    /** The better link loses those of its datagrams that are in [silent], when they go the way that is [dead]. */
    private fun withASilentBestPair(
        silent: IntRange,
        dead: Dead,
    ): TwoAgents {
        var seen = 0
        val agents =
            TwoAgents(latency = 1.milliseconds) { from, to ->
                val best = setOf(from, to) == setOf(a, b)
                val other = setOf(from, to) == setOf(otherA, otherB)
                val lost = best && seen++ in silent && (dead == Dead.BothWays || (dead == Dead.FromAlice) == (from == a))
                (best || other) && !lost
            }
        agents.signal(listOf(a, otherA).map { IceCandidate.host(it) }, listOf(b, otherB).map { IceCandidate.host(it) })
        return agents
    }

    private val TwoAgents.ofAlice get() = checkNotNull(alice.selectedPair) { "alice has none: ${alice.state}" }
    private val TwoAgents.ofBob get() = checkNotNull(bob.selectedPair) { "bob has none: ${bob.state}" }

    private val TwoAgents.met get() = alice.selectedPair != null && bob.selectedPair != null
    private val TwoAgents.useTheBest get() = ofAlice.local.base == a && ofBob.local.base == b

    @Test
    fun a_pair_that_falls_silent_does_not_hold_up_the_others() {
        var inUse = 0
        for (dead in Dead.entries) {
            for (alive in 0 until 8) {
                val label = "dead $dead after $alive datagrams"
                val agents = withASilentBestPair(alive..Int.MAX_VALUE, dead)
                assertTrue(agents.run(10.seconds) { agents.met }, "$label: alice ${agents.alice.state} bob ${agents.bob.state}")
                if (agents.useTheBest) {
                    inUse++ // from here it is consent that ends it, and only a restart helps
                } else {
                    agents.run(90.seconds) { false }
                    assertTrue(agents.alice.isConnected && agents.bob.isConnected, "$label, later")
                    assertEquals(otherA to otherB, agents.ofAlice.local.base to agents.ofBob.local.base, label)
                }
                agents.close()
            }
        }
        assertTrue(inUse < 12, "$inUse of 24 were in use already")
    }

    /** The silent pair comes back while the other one is nominated, or after: both agents end on the same pair all the same. */
    @Test
    fun a_nomination_that_arrives_late_leaves_both_on_the_same_pair() = lateNominations(Dead.BothWays)

    @Test
    fun so_does_one_that_only_bob_missed() = lateNominations(Dead.FromAlice)

    @Test
    fun so_does_one_whose_answer_only_alice_missed() = lateNominations(Dead.FromBob)

    private fun lateNominations(dead: Dead) {
        var late = 0
        for (alive in 0 until 8) {
            for (lost in 1..14) {
                val label = "dead $dead after $alive datagrams, for $lost"
                val agents = withASilentBestPair(alive until alive + lost, dead)
                assertTrue(agents.run(10.seconds) { agents.met }, "$label: alice ${agents.alice.state} bob ${agents.bob.state}")
                if (!agents.useTheBest) {
                    late++
                    agents.run(40.seconds) { false } // longer than consent lasts
                    assertTrue(agents.alice.isConnected && agents.bob.isConnected, "$label, later")
                    assertEquals(agents.ofAlice.local.base, agents.ofBob.remote.address, label)
                    assertEquals(agents.ofBob.local.base, agents.ofAlice.remote.address, label)
                }
                agents.close()
            }
        }
        assertTrue(late > 10, "$late were late")
    }
}

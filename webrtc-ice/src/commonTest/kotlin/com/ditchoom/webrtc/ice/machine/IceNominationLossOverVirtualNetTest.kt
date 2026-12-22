@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Nomination converges when the datagram that carries it, or the answer to it, is lost. The controlling agent nominates by sending
 * USE-CANDIDATE on a connectivity check and needs the binding response to promote the pair; whichever of the two is lost, the
 * retransmission must finish the job. The observable is strong: the controlling agent reaches Completed, which happens only after a
 * pair is nominated and the checklist drains (RFC 8445 section 8.1.2), and both agents then name mirror pairs.
 *
 * The losses are placed: one run loses datagram number k of the net, for each k of the first 24, which covers the first checks,
 * their answers, the nominating check and its answer in turn; further runs lose two in a row and every fourth of the first 24.
 */
class IceNominationLossOverVirtualNetTest : IceWorlds() {
    private fun lose(
        lost: (Int) -> Boolean,
        label: String,
    ) {
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)))
        w.net.dropRule = VirtualDatagramNet.DropRule { _, _, index -> lost(index) }
        val done = w.run { w.alice.machine.state is IceConnectionState.Completed && w.bob.connected }
        assertTrue(done, "$label: alice ${w.alice.machine.state} bob ${w.bob.machine.state} at ${w.net.now.raw / 1_000_000} ms")
        val a = w.alice.selected!!
        val b = w.bob.selected!!
        assertEquals(a.local.base, b.remote.address, "$label: mirror pairs")
        assertEquals(b.local.base, a.remote.address, "$label: mirror pairs")
    }

    @Test
    fun anySingleDatagramOfTheFirstTwentyFourLostStillEndsInACompletedControllingAgent() {
        for (k in 0 until 24) lose({ it == k }, "datagram $k lost")
    }

    @Test
    fun twoDatagramsInARowLostAtAnyPlaceOfTheFirstTwentyFourStillEndInACompletedControllingAgent() {
        for (k in 0 until 23) lose({ it == k || it == k + 1 }, "datagrams $k and ${k + 1} lost")
    }

    @Test
    fun everyFourthOfTheFirstTwentyFourLostStillEndsInACompletedControllingAgent() {
        lose({ it < 24 && it % 4 == 3 }, "every fourth lost")
    }

    private enum class Dead { BothWays, FromAlice, FromBob }

    /**
     * Two links each, of which the first ones reach only each other and so do the second ones. The first pair is the better one; of its
     * datagrams those in [silent] are lost, when they go the way that is [dead].
     */
    private fun withASilentBestPair(
        silent: IntRange,
        dead: Dead,
    ): World {
        val w = world(listOf(a, otherA), listOf(b, otherB), latencyMillis = 1)
        var seen = 0
        w.net.dropRule =
            VirtualDatagramNet.DropRule { from, to, _ ->
                val best = from == a.toPeerKey() && to == b.toPeerKey() || from == b.toPeerKey() && to == a.toPeerKey()
                val crossed = (from.ipv4 shr 8) != (to.ipv4 shr 8)
                when {
                    crossed -> true
                    !best -> false
                    seen++ !in silent -> false
                    else ->
                        when (dead) {
                            Dead.BothWays -> true
                            Dead.FromAlice -> from == a.toPeerKey()
                            Dead.FromBob -> from == b.toPeerKey()
                        }
                }
            }
        return w
    }

    // Of equal priority, so the higher addresses make the better pair.
    private val a = v4(1, 1, 4000)
    private val b = v4(1, 2, 5000)
    private val otherA = v4(0, 1, 4000)
    private val otherB = v4(0, 2, 5000)

    /**
     * Wherever in its check and its nomination the best pair dies, the agents meet on the other one, and stay there. When both have it in
     * use by then it is consent that ends it (RFC 7675), and only a restart helps.
     */
    @Test
    fun aPairThatFallsSilentDoesNotHoldUpTheOthers() {
        var inUse = 0
        for (dead in Dead.entries) {
            for (alive in 0 until 8) {
                val label = "dead $dead after $alive datagrams"
                val w = withASilentBestPair(alive..Int.MAX_VALUE, dead)
                val met = w.run(limit = 10_000) { w.alice.selected != null && w.bob.selected != null }
                assertTrue(met, "$label: alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
                if (w.alice.selected!!
                        .local.base == a &&
                    w.bob.selected!!
                        .local.base == b
                ) {
                    inUse++
                    continue
                }
                w.runFor(90_000)
                assertTrue(w.bothConnected(), "$label, later: alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
                assertEquals(
                    otherA,
                    w.alice.selected!!
                        .local.base,
                    label,
                )
                assertEquals(
                    otherB,
                    w.bob.selected!!
                        .local.base,
                    label,
                )
            }
        }
        assertTrue(inUse < 12, "$inUse of 24 were in use already")
    }

    /** It comes back while the other one is being nominated or has been: whichever nomination arrives first, both end on the same pair. */
    @Test
    fun aNominationThatArrivesLateAfterAllLeavesBothOnTheSamePair() = lateNominations(Dead.BothWays)

    @Test
    fun soDoesOneThatOnlyBobMissed() = lateNominations(Dead.FromAlice)

    @Test
    fun soDoesOneWhoseAnswerOnlyAliceMissed() = lateNominations(Dead.FromBob)

    private fun lateNominations(dead: Dead) {
        var late = 0
        for (alive in 0 until 8) {
            for (lost in 1..14) {
                val label = "dead $dead after $alive datagrams, for $lost"
                val w = withASilentBestPair(alive until alive + lost, dead)
                val met = w.run(limit = 10_000) { w.alice.selected != null && w.bob.selected != null }
                assertTrue(met, "$label: alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
                if (w.alice.selected!!
                        .local.base == a &&
                    w.bob.selected!!
                        .local.base == b
                ) {
                    continue // it came back in time
                }
                late++
                w.runFor(40_000) // longer than consent lasts
                assertTrue(w.bothConnected(), "$label, later: alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
                assertEquals(
                    w.alice.selected!!
                        .local.base,
                    w.bob.selected!!
                        .remote.address,
                    label,
                )
                assertEquals(
                    w.bob.selected!!
                        .local.base,
                    w.alice.selected!!
                        .remote.address,
                    label,
                )
            }
        }
        assertTrue(late > 10, "$late were late")
    }

    /** Pairs worked, and what was missing is the answer to every nomination: that is what the failure says, at the one that nominates. */
    @Test
    fun aSessionWithWorkingPairsAndNoAnswerToItsNominationsSaysSo() {
        val w = world(listOf(a), listOf(b), latencyMillis = 1)
        var toldByBob = 0
        w.net.dropRule = VirtualDatagramNet.DropRule { from, _, _ -> from == b.toPeerKey() && toldByBob++ >= 2 }
        assertTrue(w.run(limit = 60_000) { w.alice.machine.state is IceConnectionState.Failed }, "${w.alice.machine.state}")
        assertEquals(IceConnectionState.Failed(IceFailureReason.NoPairNominated(1)), w.alice.machine.state)
    }
}

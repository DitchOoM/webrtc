@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.datagramsim.MS
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The system does not let a check out. A silent peer needs 50 ms between checks. */
class IceCheckNotPermittedTest : IceWorlds() {
    private val a1 = v4(0, 1, 4000)
    private val b1 = v4(0, 2, 5000)

    /** Alice's sends that [refused] picks by their number do not leave, and she is told why. Answers when each was tried, in milliseconds. */
    private fun World.refusing(
        why: DatagramRefusal.PeerRefusal,
        refused: (Int) -> Boolean,
    ): List<Long> {
        val tried = ArrayList<Long>()
        net.dropRule =
            VirtualDatagramNet.DropRule { from, to, _ ->
                (from == a1.toPeerKey() && refused(tried.size)).also {
                    if (from == a1.toPeerKey()) tried += net.now.raw / MS
                    if (it) alice.machine.onPeerRefused(to, from, why, net.now)
                }
            }
        return tried
    }

    @Test
    fun aRefusalThatPassesCostsOneIntervalAndNotHalfASecond() {
        val w = world(listOf(a1), listOf(b1), latencyMillis = 1)
        w.refusing(DatagramRefusal.PeerRefusal.NotPermitted) { it == 0 }
        assertTrue(w.run { w.alice.selected != null && w.bob.selected != null })
        assertEquals(54, w.net.now.raw / MS, "50, and the two exchanges")
    }

    /** The pair carries data already when the check that nominates it is refused: 2 ms for the first check, 50, and 2 again. */
    @Test
    fun theNominationIsSentAgainAsWell() {
        val w = world(listOf(a1), listOf(b1), latencyMillis = 1)
        val tried = w.refusing(DatagramRefusal.PeerRefusal.NotPermitted) { it == 2 }
        assertTrue(w.run { w.alice.selected != null })
        assertEquals(listOf(0L, 1L, 2L), tried.take(3), "the check, an answer and the nomination")
        assertEquals(54, w.net.now.raw / MS)
    }

    /** What the transaction does by itself (RFC 8489 section 6.2.1), and one send more. */
    @Test
    fun aRefusalThatStaysIsMetOnceMoreAndNoOftener() {
        fun timesOf(why: DatagramRefusal.PeerRefusal): List<Long> {
            val w = world(listOf(a1), listOf(b1), latencyMillis = 1)
            val tried = w.refusing(why) { true }
            w.net.dropRule.let { mine ->
                w.net.dropRule =
                    VirtualDatagramNet.DropRule { f, t, i -> mine!!.drops(f, t, i) || f == b1.toPeerKey() }
            }
            assertTrue(w.run { w.alice.machine.state is IceConnectionState.Failed })
            assertIs<IceConnectionState.Failed>(w.alice.machine.state)
            return tried
        }
        val silent = timesOf(DatagramRefusal.PeerRefusal.Unreachable.Host)
        assertEquals(listOf(0L, 500L, 1_500L, 3_500L), silent.take(4))
        assertEquals(silent.take(1) + 50L + silent.drop(1), timesOf(DatagramRefusal.PeerRefusal.NotPermitted))
    }
}

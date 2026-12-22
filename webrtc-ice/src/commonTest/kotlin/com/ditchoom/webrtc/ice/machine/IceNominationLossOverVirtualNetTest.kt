@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceConnectionState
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
}

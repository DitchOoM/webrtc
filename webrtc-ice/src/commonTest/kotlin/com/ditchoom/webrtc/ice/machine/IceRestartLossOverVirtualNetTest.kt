@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * An ICE restart (RFC 8445 section 9) converges when one of the datagrams after it is lost. A Wi-Fi to cellular flip restarts both
 * agents; they gather on a new interface, signal again and nominate again, and the fresh checks, including the nomination, must get
 * through on the retransmissions. Two observables: the selected pair moves to the new interface (10.9.x.x) and the restart
 * regenerates the local credentials. The loss is placed: for each k of the first 16 datagrams after the restart, one run loses
 * number k.
 */
class IceRestartLossOverVirtualNetTest : IceWorlds() {
    private fun restartLosing(
        lost: (Int) -> Boolean,
        label: String,
    ) {
        val oldA = v4(0, 1, 4000)
        val oldB = v4(0, 2, 5000)
        val newA = v4(9, 1, 4000)
        val newB = v4(9, 2, 5000)
        val w = world(listOf(oldA), listOf(oldB))
        assertTrue(w.run { w.bothConnected() }, "$label: initial connection")
        w.runFor(10)
        val before = w.alice.machine.localCredentials

        var seen = -1
        var restartedAt = Int.MAX_VALUE
        w.net.dropRule =
            VirtualDatagramNet.DropRule { _, _, index ->
                seen = index
                index >= restartedAt && lost(index - restartedAt)
            }
        w.alice.machine.restart(w.net.now)
        w.bob.machine.restart(w.net.now)
        restartedAt = seen + 1
        w.runFor(1)
        // The new interface comes up: one more end on each host.
        w.alice.host.add(newA.toPeerKey(), w.net.link(newA.toPeerKey()))
        w.bob.host.add(newB.toPeerKey(), w.net.link(newB.toPeerKey()))
        w.alice.machine.setRemoteCredentials(w.bob.machine.localCredentials)
        w.bob.machine.setRemoteCredentials(w.alice.machine.localCredentials)
        w.alice.machine.addLocalCandidate(IceCandidate.host(newA))
        w.bob.machine.addLocalCandidate(IceCandidate.host(newB))
        w.alice.machine.addRemoteCandidate(IceCandidate.host(newB))
        w.bob.machine.addRemoteCandidate(IceCandidate.host(newA))
        val moved = w.run { (w.alice.machine.path as? IcePath.Nominated)?.pair?.local?.base == newA && w.bob.connected }
        assertTrue(moved, "$label: alice re-nominates on the new interface: ${w.alice.machine.state} ${w.alice.machine.path}")
        assertNotEquals(before, w.alice.machine.localCredentials, "$label: restart regenerates local credentials")
        assertEquals(
            newB,
            w.alice.selected!!
                .remote.address,
            "$label: the remote end of the pair is the new interface too",
        )
    }

    @Test
    fun aRestartWithNothingLostMovesToTheNewInterface() {
        restartLosing({ false }, "no loss")
    }

    @Test
    fun anySingleOneOfTheFirstSixteenDatagramsAfterTheRestartLostStillEndsOnTheNewInterface() {
        for (k in 0 until 16) restartLosing({ it == k }, "datagram $k after the restart lost")
    }

    @Test
    fun theFirstFourDatagramsAfterTheRestartLostStillEndOnTheNewInterface() {
        restartLosing({ it < 4 }, "first four lost")
    }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * When no pair can ever be reached, the checklist runs out and the typed terminal failure is AllPairsFailed rather than a hang. Two
 * hosts that can reach nothing of each other's stand in for host-only candidates across two symmetric NATs (the NAT behaviour itself
 * is NatSiteOverVirtualNetTest).
 */
class IceAllPairsFailedOverVirtualNetTest : IceWorlds() {
    @Test
    fun hostsThatReachNothingOfEachOthersEndInATypedAllPairsFailedAndNotAHang() {
        val w = world(listOf(v4(0, 2, 5000)), listOf(v4(1, 2, 5000)))
        w.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
        assertTrue(w.run(limit = 300_000) { w.alice.machine.state is IceConnectionState.Failed }, "failed: ${w.alice.machine.state}")
        val failed = assertIs<IceConnectionState.Failed>(w.alice.machine.state)
        assertIs<IceFailureReason.AllPairsFailed>(failed.reason, "host-only across symmetric NATs fails with AllPairsFailed")
    }
}

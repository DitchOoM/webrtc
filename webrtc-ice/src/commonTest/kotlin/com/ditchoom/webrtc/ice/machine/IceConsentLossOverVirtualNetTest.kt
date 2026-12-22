@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.vnet.CountingBufferFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Consent freshness survives loss (RFC 7675): both peers stay alive on a lossy link, a dropped consent check never fails the pair,
 * and the next paced check reconverges. The interval is compressed (many refresh cycles in the window) inside a timeout long enough
 * to take several lost refreshes in a row. The loss is placed: every fifth datagram of the net, for the whole window (and, in the
 * second test, the first five of every ten). Allocations over the window scale with the messages sent, one buffer per consent
 * check, and not with the timer ticks.
 */
class IceConsentLossOverVirtualNetTest : IceWorlds() {
    private val counting = CountingBufferFactory(BufferFactory.Default)
    override val factory: BufferFactory get() = counting

    private fun survives(lost: (Int) -> Boolean) {
        val config = IceConfig(bufferFactory = factory, consentInterval = 1.seconds, consentTimeout = 10.seconds)
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)), config = config)
        assertTrue(w.run { w.bothConnected() }, "connects")
        w.net.dropRule = VirtualDatagramNet.DropRule { _, _, index -> lost(index) }
        val allocationsAfterConnect = counting.allocations
        val window = 16
        w.runFor(window * 1_000L)
        assertTrue(w.alice.connected && w.bob.connected, "still live after ${window}s: ${w.alice.machine.state} ${w.bob.machine.state}")
        assertEquals(false, w.alice.machine.state is IceConnectionState.Failed)
        val growth = counting.allocations - allocationsAfterConnect
        assertTrue(growth > 0, "consent refreshes keep flowing under loss ($growth)")
        assertTrue(growth < window * 80, "allocations scale with messages, not timer ticks ($growth over $window cycles)")
    }

    @Test
    fun everyFifthDatagramLostForTheWholeWindowNeverFailsConsent() = survives { it % 5 == 4 }

    @Test
    fun theFirstFiveOfEveryTenLostForTheWholeWindowNeverFailsConsent() = survives { it % 10 < 5 }
}

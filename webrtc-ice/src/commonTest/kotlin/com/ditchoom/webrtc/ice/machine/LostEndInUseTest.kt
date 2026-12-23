@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.datagramsim.MS
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.DataCarrier
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The local end under the pair in use dies while the agent has another end. A pair both sides have agreed on takes its place at once; one that only
 * answered does not, because one side may not go over to it alone (RFC 8445 sections 8.1.1 and 12.1).
 */
class LostEndInUseTest : IceWorlds() {
    // Of equal priority, so the higher addresses make the better pair.
    private val a = v4(1, 1, 4000)
    private val b = v4(1, 2, 5000)
    private val otherA = v4(0, 1, 4000)
    private val otherB = v4(0, 2, 5000)

    /** The better pair answers its check, is silent until the other one has been nominated, and is taken back then: both are agreed on, and it is in use. */
    private fun twoAgreedOn(): World =
        checkNotNull((1..12).firstNotNullOfOrNull { twoAgreedOn(silentFrom = it) }) { "the better one never came back to both" }

    private fun twoAgreedOn(silentFrom: Int): World? {
        val w = world(listOf(a, otherA), listOf(b, otherB), latencyMillis = 1)
        var isSilent = false
        var seen = 0
        w.net.dropRule =
            VirtualDatagramNet.DropRule { from, to, _ ->
                val best = from == a.toPeerKey() && to == b.toPeerKey() || from == b.toPeerKey() && to == a.toPeerKey()
                val crossed = (from.ipv4 shr 8) != (to.ipv4 shr 8)
                if (best && ++seen == silentFrom) isSilent = true
                crossed || (best && isSilent)
            }
        if (!w.run(limit = 10_000) {
                w.alice.selected
                    ?.local
                    ?.base == otherA &&
                    w.bob.selected
                        ?.local
                        ?.base == otherB
            }
        ) {
            return null
        }
        isSilent = false
        seen = 100
        return w.takeIf {
            it.run(limit = 20_000) {
                w.alice.selected
                    ?.local
                    ?.base == a &&
                    w.bob.selected
                        ?.local
                        ?.base == b
            }
        }
    }

    /** From the loss of [side]'s end on, each sends every 50 ms; the time until something came to both. */
    private fun World.untilDataFlows(side: Peer): Long {
        side.links.first().close()
        val at = net.now.raw
        while (net.now.raw < at + 60_000 * MS) {
            alice.upper.send(byteArrayOf(0x16, 1))
            bob.upper.send(byteArrayOf(0x16, 2))
            runFor(50)
            // What was on its way over the old pair arrives within a millisecond.
            if (listOf(alice, bob).all { p -> p.upper.received.any { it.at.raw > at + 1 * MS } }) return (net.now.raw - at) / MS
        }
        return Long.MAX_VALUE
    }

    @Test
    fun aPairThatWasAgreedOnTakesItsPlace() {
        for (controlling in listOf(true, false)) {
            val w = twoAgreedOn()
            val side = if (controlling) w.alice else w.bob
            val took = w.untilDataFlows(side)
            assertTrue(took <= 2_000, "controlling=$controlling: $took ms")
            w.runFor(90_000)
            assertTrue(w.bothConnected(), "controlling=$controlling: alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
            assertEquals(
                otherA,
                w.alice.selected
                    ?.local
                    ?.base,
            )
            assertEquals(
                otherB,
                w.bob.selected
                    ?.local
                    ?.base,
            )
            assertTrue(side.upper.losses.isEmpty(), "the layer above has not lost its link")
        }
    }

    /** Its last answer may be longer ago than a consent lasts: then it is asked first, and nothing is sent to it before it answers (RFC 7675 section 5.1). */
    @Test
    fun oneThatWasNotAskedForLongIsAskedFirst() {
        for (controlling in listOf(true, false)) {
            val w = twoAgreedOn()
            w.runFor(60_000)
            val side = if (controlling) w.alice else w.bob
            side.links.first().close()
            w.run(limit = w.net.now.raw / MS + 1) { side.machine.state is IceConnectionState.Failed }
            assertEquals(IceConnectionState.Failed(IceFailureReason.LocalEndLost(side.addresses.first())), side.machine.state)
            assertEquals(DataCarrier.None, side.machine.carrier)
            w.runFor(5)
            assertEquals(side.addresses.last(), side.selected?.local?.base, "controlling=$controlling")
            w.runFor(90_000)
            assertTrue(w.bothConnected(), "controlling=$controlling: alice ${w.alice.machine.state} bob ${w.bob.machine.state}")
        }
    }

    /** The second pair works and nobody has nominated it. */
    @Test
    fun aPairNobodyAgreedOnDoesNot() {
        for (controlling in listOf(true, false)) {
            val w = world(listOf(a, otherA), listOf(b, otherB), latencyMillis = 1)
            assertTrue(w.run { w.alice.selected != null && w.bob.selected != null })
            w.runFor(500)
            val side = if (controlling) w.alice else w.bob
            val end = checkNotNull(side.selected).local.base
            side.links[side.addresses.indexOf(end)].close()
            w.runFor(1)
            assertLost(side, end)
            w.runFor(20_000)
            assertLost(side, end)
        }
    }

    private fun assertLost(
        side: Peer,
        end: TransportAddress,
    ) {
        assertEquals(IceConnectionState.Failed(IceFailureReason.LocalEndLost(end)), side.machine.state)
        assertIs<DataCarrier.None>(side.machine.carrier)
        assertTrue(side.upper.losses.isEmpty(), "the layer above has not lost its link")
    }

    /** Before a pair is nominated there is nothing to agree on yet: the next one that answers is nominated, without the patience for a silent one. */
    @Test
    fun beforeTheNominationTheNextOneIsNominatedAtOnce() {
        for (after in 1L..6L) {
            val w = world(listOf(a, otherA), listOf(b, otherB), latencyMillis = 1)
            w.runFor(after)
            if (w.alice.selected != null) continue
            w.alice.links
                .first()
                .close()
            val at = w.net.now.raw
            assertTrue(w.run(limit = at / MS + 1_000) { w.alice.selected != null }, "after $after: ${w.alice.machine.state}")
            assertEquals(
                otherA,
                w.alice.selected
                    ?.local
                    ?.base,
            )
        }
    }
}

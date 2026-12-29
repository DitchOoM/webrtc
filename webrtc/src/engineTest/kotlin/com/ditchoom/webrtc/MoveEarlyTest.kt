@file:OptIn(InternalLinkLoopApi::class)

package com.ditchoom.webrtc

import com.ditchoom.io.datagram.InternalLinkLoopApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A phone goes from mobile back to its Wi-Fi, as measured on one: Wi-Fi becomes the default network while mobile still works, and two seconds later
 * mobile ends without a word. Both sides send ten numbered messages a second all the time, and the applications negotiate as the W3C's example does.
 */
class MoveEarlyTest {
    /** Wi-Fi comes, is the default network at once, and mobile ends without a word [MOBILE_STAYS] later. */
    private suspend fun RoamWorld.returnsToWifi(): Long {
        val at = test.currentTime
        phone.addresses.value = listOf(MOBILE, WIFI)
        phone.defaultIs("wifi", WIFI)
        delay(MOBILE_STAYS)
        dies(MOBILE)
        return at
    }

    private fun aMove(
        phoneOffers: Boolean,
        peerWatches: Boolean = false,
    ) = sessionTest {
        val world = RoamWorld(this, phoneOffers, peerWatches)
        world.connected()
        val at = world.returnsToWifi()
        delay(20_000)
        assertEquals(WIFI, world.phone.local())
        for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
        assertEquals(1, world.phone.asked.size, "${world.phone.asked}")
        assertEquals(listOf(MOBILE, WIFI), world.rodeSince(at), "never on both")
        world.nothingLostOrTwice()
    }

    @Test
    fun theDataIsOnWifiBeforeMobileEnds() = aMove(phoneOffers = true)

    /** Then the peer chooses the pair, as a browser may. */
    @Test
    fun alsoWhenThePeerChooses() = aMove(phoneOffers = false)

    @Test
    fun alsoWhenThePeerWatchesItsNetworkToo() = aMove(phoneOffers = true, peerWatches = true)

    @Test
    fun bothMoveAtOnce() =
        sessionTest {
            val world = RoamWorld(this, peerWatches = true)
            world.connected()
            val at = currentTime
            world.peer.addresses.value = listOf(BOB, OTHER_BOB)
            world.peer.defaultIs("other", OTHER_BOB)
            world.returnsToWifi()
            world.dies(BOB)
            delay(20_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(OTHER_BOB, world.peer.local())
            for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
            assertTrue(world.phone.asked.size + world.peer.asked.size <= 2, "${world.phone.asked}, ${world.peer.asked}")
            world.nothingLostOrTwice()
        }

    @Test
    fun withoutThePolicyNothingIsAsked() =
        sessionTest {
            val world = RoamWorld(this, phoneWatches = false)
            world.connected()
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(20_000)
            assertEquals(emptyList(), world.phone.asked)
            assertEquals(MOBILE, world.phone.local())
        }

    /** The network is there before it has an address, and nobody asks until it has one. */
    @Test
    fun theAddressComesLater() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.phone.defaultIs("wifi")
            delay(500)
            assertEquals(emptyList(), world.phone.asked)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(1)
            assertEquals(listOf(at + 500), world.phone.asked)
            delay(MOBILE_STAYS - 501)
            world.dies(MOBILE)
            delay(20_000)
            assertEquals(WIFI, world.phone.local())
            assertTrue(world.peer.longestSilence(at) <= 300)
            assertEquals(1, world.phone.asked.size)
        }

    /** On the phone: what the system said of the addresses came before what it said of the network, and mobile had none for an instant. */
    @Test
    fun theNetworkBeforeLosesItsAddressesFirst() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs(MOBILE)
            delay(1)
            world.phone.defaultIs("wifi", WIFI)
            delay(MOBILE_STAYS)
            world.dies(MOBILE)
            delay(20_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(listOf(0L), world.phone.asked.map { it - at })
            assertTrue(world.peer.longestSilence(at) <= 300)
            world.nothingLostOrTwice()
        }

    /** The first address leads nowhere, the second one does, and the restart for the first has already ended on mobile. */
    @Test
    fun aSecondAddressIsTriedWhenTheFirstDidNotHelp() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.dies(WIFI)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(500)
            world.phone.addresses.value = listOf(MOBILE, WIFI, WIFI_2)
            world.phone.defaultIs("wifi", WIFI, WIFI_2)
            delay(20_000)
            assertEquals(WIFI_2, world.phone.local())
            assertEquals(2, world.phone.asked.size, "${world.phone.asked.map { it - at }}")
            assertTrue(world.peer.longestSilence(at) <= 300)
            world.nothingLostOrTwice()
        }

    /** The second address comes while the descriptions for the first are on their way, and the first one works. */
    @Test
    fun aSecondAddressIsToldWhenTheFirstHasHadItsTime() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.signalling = 700
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(500)
            world.phone.addresses.value = listOf(MOBILE, WIFI, WIFI_2)
            world.phone.defaultIs("wifi", WIFI, WIFI_2)
            delay(20_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(listOf(0L, 1_500L), world.phone.asked.map { it - at })
            assertEquals(listOf(WIFI), world.rodeSince(at + 1_500))
            world.nothingLostOrTwice()
        }

    /** Wi-Fi is the default network and leads nowhere: the call stays where it was, and it is tried once. */
    @Test
    fun aWifiThatLeadsNowhereChangesNothing() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                val world = RoamWorld(this, phoneOffers)
                world.connected()
                val at = currentTime
                world.dies(WIFI)
                world.phone.addresses.value = listOf(MOBILE, WIFI)
                world.phone.defaultIs("wifi", WIFI)
                delay(60_000)
                assertEquals(MOBILE, world.phone.local())
                for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
                assertEquals(1, world.phone.asked.size)
                world.nothingLostOrTwice()
            }
        }

    /** Nobody carries the restart out: the data goes on over mobile as long as that works. */
    @Test
    fun withoutSignallingTheOldPathServesOn() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            world.signalling = NEVER
            val at = currentTime
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(120_000)
            for (h in listOf(world.phone, world.peer)) {
                assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
            }
            assertEquals(1, world.phone.asked.size)
            assertIs<PeerConnectionState.Restarting>(world.phone.pc.connectionState.value)
            world.nothingLostOrTwice()
        }

    /** The descriptions take longer than mobile stays: silent from its end until the answer is here, and not longer. */
    @Test
    fun slowSignallingCostsWhatItIsLate() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            world.signalling = 2_000
            val at = world.returnsToWifi()
            delay(30_000)
            val late = 2 * world.signalling - MOBILE_STAYS
            assertTrue(world.phone.longestSilence(at) <= late + 1_000, "silent for ${world.phone.longestSilence(at)} ms")
            assertEquals(WIFI, world.phone.local())
            world.nothingLostOrTwice()
        }

    /** With one network a silence is no reason for an offer, however long it lasts. As soon as there is another address there is one. */
    @Test
    fun aSilenceWithoutAnotherAddressAsksForNothing() =
        sessionTest {
            val world = RoamWorld(this, hearing = Hearing.Nothing)
            world.connected()
            world.dies(MOBILE)
            delay(15_000)
            assertEquals(emptyList(), world.phone.asked)
            world.phone.addresses.value += WIFI
            val at = currentTime
            delay(3_000)
            assertEquals(1, world.phone.asked.size, "${world.phone.asked}")
            assertTrue(world.phone.asked.single() - at <= 1_000, "after ${world.phone.asked.single() - at} ms")
            assertEquals(WIFI, world.phone.local())
            world.nothingLostOrTwice()
        }

    /** Back and forth a second each: the pauses grow, and once it is quiet the data is where the system sends. */
    @Test
    fun aFlappingNetworkIsNotFollowedEachTime() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            repeat(30) {
                world.phone.defaultIs("wifi", WIFI)
                delay(500)
                world.phone.defaultIs("mobile", MOBILE)
                delay(500)
            }
            world.phone.defaultIs("wifi", WIFI)
            delay(60_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(FLAPPING, world.phone.asked.map { it - at })
            for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
            world.nothingLostOrTwice()
        }

    /** A cable beside the default network, or a tunnel: a pair that never stood on the default network is not moved. The peer is told of the new one. */
    @Test
    fun aPairOnAnotherNetworkStays() =
        sessionTest {
            val world = RoamWorld(this)
            world.phone.defaultIs("office", "10.0.1.20")
            world.connected()
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(20_000)
            assertEquals(listOf(10_000L), world.phone.asked)
            assertEquals(MOBILE, world.phone.local())
            assertEquals(listOf(MOBILE), world.rodeSince(10_000))
        }

    /**
     * On the phone, leaving Wi-Fi: the first restart finds only an interface it may not use, after the peer has answered it already, and mobile comes 0.4
     * seconds later.
     */
    @Test
    fun aRestartThatFoundNoEndIsAskedForAgain() =
        sessionTest {
            // The last one: mobile comes after the addresses were read, and before what they lead to is known.
            for ((signalling, planTakes, comes) in listOf(
                Triple(1L, 0L, 400L),
                Triple(1L, 10L, 400L),
                Triple(40L, 100L, 400L),
                Triple(1L, 100L, 50L),
            )) {
                val world = RoamWorld(this)
                world.net.refuses = { it.ip == addressOf(REFUSED, 0).ip }
                world.connected()
                world.signalling = signalling
                world.planTakes = planTakes
                val at = currentTime
                world.dies(MOBILE)
                world.phone.noDefault()
                world.phone.addresses.value = listOf(REFUSED)
                delay(comes)
                world.phone.addresses.value = listOf(REFUSED, WIFI)
                delay(20_000)
                assertEquals(WIFI, world.phone.local())
                assertTrue(
                    world.phone.longestSilence(at) <= 2_000,
                    "with $signalling, $planTakes, $comes: silent for ${world.phone.longestSilence(at)} ms",
                )
                // Told that there is no more, the peer cannot be told of it; as long as the restart is on no network, it is told.
                assertEquals(1, world.phone.asked.size, "with $signalling, $planTakes, $comes: ${world.phone.asked.map { it - at }}")
                world.nothingLostOrTwice()
            }
        }

    /** Nobody says that the network has changed. The address a restart was asked for is gone at once, and there is another one. */
    @Test
    fun anAddressThatIsGoneBeforeTheRestartHasAPair() =
        sessionTest {
            val world = RoamWorld(this, hearing = Hearing.Nothing)
            world.connected()
            world.dies(MOBILE)
            world.phone.addresses.value = listOf(WIFI)
            while (world.phone.asked.isEmpty()) delay(1)
            val at = currentTime
            world.dies(WIFI)
            world.phone.addresses.value = listOf(WIFI_2)
            delay(20_000)
            assertEquals(WIFI_2, world.phone.local())
            for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 3_000, "silent for ${h.longestSilence(at)} ms")
            world.nothingLostOrTwice()
        }

    private companion object {
        const val MOBILE_STAYS = 2_000L
        const val WIFI_2 = "10.0.1.10"
        const val REFUSED = "10.0.1.7"
        const val OTHER_BOB = "10.0.0.8"

        /** Pauses of 1, 2, 4 and 8 seconds, and then the next time the system names a network the data is not on: half a second later, as it goes to and fro. */
        val FLAPPING = listOf(0L, 1_500L, 4_000L, 8_500L, 17_000L)
    }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.localSocket
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Both sides watch their networks and ask for restarts, and signalling is slower than the networks: they agree in the end, and then nobody asks. */
class TwoRoamersTest {
    private fun RoamWorld.sides() = listOf(phone, peer)

    /** Each stands on one of its addresses and names the other's, wants nothing, and the peer was told of all it has. */
    private fun RoamWorld.assertAgreed(since: Long) {
        val pairs =
            sides().map {
                (assertIs<PeerConnectionState.Connected>(it.pc.connectionState.value).path as SelectedPath.Known).pair
            }
        assertEquals(pairs[0].local.localSocket, pairs[1].remote.address)
        assertEquals(pairs[1].local.localSocket, pairs[0].remote.address)
        for (h in sides()) {
            assertTrue(h.local() in h.addresses.value, "${h.local()} of ${h.addresses.value}")
            assertEquals(NegotiationNeed.NotNeeded, h.pc.negotiationNeeded.value)
            val newest =
                h.told
                    .last()
                    .first.generation
            val told = h.told.filter { it.first.generation == newest }.map { it.second }
            assertTrue(h.toldOf(told.first()).containsAll(h.addresses.value), "${h.toldOf(told.first())} of ${h.addresses.value}")
            assertTrue(h.longestSilence(since) <= 300, "silent for ${h.longestSilence(since)} ms")
            h.nothingAfterTheEnd()
        }
        nothingLostOrTwice()
    }

    private enum class Act { PhoneComes, PhoneGoes, PeerComes, PeerGoes, Signals, Dark }

    private suspend fun TestScope.follow(acts: List<Act>) {
        val world = RoamWorld(this, peerWatches = true)
        world.connected(quietly = true)
        world.signalsPass.value = false
        var next = 50

        fun RoamHost.comes(prefix: String) {
            addresses.value += "$prefix${next++}"
        }

        fun RoamHost.goes() {
            addresses.value.firstOrNull()?.let(world::dies)
            addresses.value = addresses.value.drop(1)
        }
        for (act in acts) {
            when (act) {
                Act.PhoneComes -> world.phone.comes("10.0.1.")
                Act.PhoneGoes -> world.phone.goes()
                Act.PeerComes -> world.peer.comes("10.0.0.")
                Act.PeerGoes -> world.peer.goes()
                Act.Signals -> world.signalsPass.value = !world.signalsPass.value
                Act.Dark -> world.isDark = !world.isDark
            }
            delay(100)
        }
        world.signalsPass.value = true
        world.isDark = false
        if (world.phone.addresses.value
                .isEmpty()
        ) {
            world.phone.comes("10.0.1.")
        }
        if (world.peer.addresses.value
                .isEmpty()
        ) {
            world.peer.comes("10.0.0.")
        }
        world.quiet(45_000)
        val asked = world.sides().map { it.asked.size }
        // The data is looked at in the last half of the minute: what is silent or asked for in the first half is not said by its numbers.
        world.quiet(60_000, lead = 30_000)
        assertEquals(asked, world.sides().map { it.asked.size }, "somebody asks again")
        world.assertAgreed(currentTime - 30_000)
        for (h in world.sides()) h.pc.close()
        assertEquals(emptySet(), world.net.openEnds)
    }

    private fun everyOrderOfTwoBeginningWith(a: Act) {
        for (b in Act.entries) {
            sessionTest {
                try {
                    follow(listOf(a, b))
                } catch (e: Throwable) {
                    throw AssertionError("$a, $b: ${e.message}", e)
                }
            }
        }
    }

    // One test for each first act, for the orders of all of them are more than a browser's thread may be held for.
    @Test
    fun everyOrderOfTwoBeginningWithPhoneComes() = everyOrderOfTwoBeginningWith(Act.PhoneComes)

    @Test
    fun everyOrderOfTwoBeginningWithPhoneGoes() = everyOrderOfTwoBeginningWith(Act.PhoneGoes)

    @Test
    fun everyOrderOfTwoBeginningWithPeerComes() = everyOrderOfTwoBeginningWith(Act.PeerComes)

    @Test
    fun everyOrderOfTwoBeginningWithPeerGoes() = everyOrderOfTwoBeginningWith(Act.PeerGoes)

    @Test
    fun everyOrderOfTwoBeginningWithSignals() = everyOrderOfTwoBeginningWith(Act.Signals)

    @Test
    fun everyOrderOfTwoBeginningWithDark() = everyOrderOfTwoBeginningWith(Act.Dark)

    @Test
    fun everyFirstActHasItsTest() = assertEquals(6, Act.entries.size, "a new act needs a test of its own above")

    /** Ten times in ten seconds on both sides, with offers that cross and candidates that come when their generation is over. */
    @Test
    fun bothNetworksFlapAndTheTwoAgree() =
        sessionTest {
            for (signalling in listOf(1L, 40L, 700L)) {
                val world = RoamWorld(this, peerWatches = true)
                world.connected()
                world.signalling = signalling
                world.tricklesLater = { 600 }
                var most = 0
                repeat(10) {
                    world.phone.addresses.value = listOf(MOBILE, WIFI)
                    world.peer.addresses.value = listOf(BOB, OTHER)
                    delay(500)
                    most = maxOf(most, world.net.openEnds.size)
                    world.phone.addresses.value = listOf(MOBILE)
                    world.peer.addresses.value = listOf(BOB)
                    delay(500)
                }
                world.phone.addresses.value = listOf(MOBILE, WIFI)
                world.peer.addresses.value = listOf(BOB, OTHER)
                world.quiet(90_000, lead = 30_000)
                for (h in world.sides()) assertTrue(h.asked.size <= 8, "${h.asked}")
                assertTrue(most <= 12, "$most sockets of both")
                world.assertAgreed(currentTime - 30_000)
                for (h in world.sides()) assertTrue(h.ends.size <= 2, "${h.ends}")
            }
        }

    /** The way to the peer is gone for a minute. The offer waits, a network more costs nothing more, and the data goes on all the time. */
    @Test
    fun aMinuteWithoutSignallingCostsNothing() =
        sessionTest {
            val world = RoamWorld(this, peerWatches = true)
            world.connected()
            val at = currentTime
            world.signalsPass.value = false
            for (n in 1..6) {
                world.phone.addresses.value += "10.0.1.${50 + n}"
                delay(10_000)
            }
            assertEquals(1, world.phone.asked.size, "${world.phone.asked}")
            assertTrue(world.phone.ends.size <= 8, "${world.phone.ends}")
            world.signalsPass.value = true
            delay(60_000)
            world.assertAgreed(at)
            assertTrue(world.phone.asked.size <= 3, "${world.phone.asked}")
        }

    /** An application that takes its offer back when nobody answers is asked again at once, and nothing of the offers before stays. */
    @Test
    fun offersThatAreTakenBackLeaveNothing() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.signalling = NEVER
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            repeat(30) {
                delay(2_000)
                assertEquals(it + 1, world.phone.asked.size)
                assertTrue(world.phone.ends.size <= 3, "${world.phone.ends}")
                world.signalling = if (it == 29) 40 else NEVER
                world.phone.pc
                    .rollback()
                    .orFail()
            }
            delay(30_000)
            world.assertAgreed(at)
            assertEquals(setOf(MOBILE, WIFI), world.phone.ends.mapTo(HashSet()) { "${it.ip}" })
            assertEquals(2, world.phone.ends.size)
        }

    /** The application takes an offer back after two seconds, and the answer to it comes after that, when the next one is out. */
    @Test
    fun anAnswerToAnOfferThatWasTakenBackEndsNothing() =
        sessionTest {
            for (signalling in listOf(1_050L, 1_500L, 2_500L)) {
                val world = RoamWorld(this)
                world.connected()
                world.answersMayComeLate = true
                world.signalling = signalling
                world.phone.addresses.value = listOf(MOBILE, WIFI)
                repeat(4) {
                    delay(2_000)
                    if (world.phone.pc.negotiation.value.state == SignalingState.HaveLocalOffer) {
                        world.phone.pc
                            .rollback()
                            .orFail()
                    }
                }
                world.quiet(120_000, lead = 30_000)
                assertTrue(world.phone.refused > 0, "no answer came late")
                world.assertAgreed(currentTime - 30_000)
            }
        }

    private companion object {
        const val OTHER = "10.0.0.8"
    }
}

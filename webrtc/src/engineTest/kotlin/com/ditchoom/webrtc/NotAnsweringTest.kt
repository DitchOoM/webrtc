package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.SecondRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** When the application hears that the peer does not answer, and that it does again. */
class NotAnsweringTest {
    private class Heard(
        val at: Long,
        val state: PeerConnectionState,
    ) {
        override fun toString() = "$at: $state"
    }

    private fun TestScope.watch(pc: PeerConnection): List<Heard> {
        val heard = ArrayList<Heard>()
        backgroundScope.launch { pc.connectionState.collect { heard += Heard(currentTime, it) } }
        return heard
    }

    private fun List<Heard>.silences() = filter { it.state is PeerConnectionState.NotAnswering }

    /** The path says which one, and the mark when the first question went out that has no answer. The first message of the peer's takes it back. */
    @Test
    fun itIsToldWithinSecondsAndTakenBackByTheFirstMessage() =
        sessionTest {
            val world = RoamWorld(this, hearing = Hearing.Nothing)
            world.connected()
            val before = world.phone.pc.connectionState.value
            val heard = watch(world.phone.pc)
            delay(1)
            val at = currentTime
            world.isDark = true
            delay(9_000)
            val state = assertIs<PeerConnectionState.NotAnswering>(world.phone.pc.connectionState.value)
            val told = heard.silences().single().at
            assertTrue(told - at in 4_000..6_500, "told after ${told - at}")
            assertEquals((before as PeerConnectionState.Connected).path, state.path)
            assertTrue(currentTime - state.since.elapsedNow().inWholeMilliseconds - at in 0..2_500, "${state.since.elapsedNow()}")
            world.isDark = false
            val back = currentTime
            delay(5_000)
            assertEquals(before, world.phone.pc.connectionState.value)
            // Within one pause between two questions, of which the longest is 2.4 seconds, or sooner by the peer's first message.
            assertTrue(heard.last().at - back <= 2_500, "after ${heard.last().at - back}")
            assertEquals(1, heard.silences().size, "$heard")
        }

    /** Nobody sends anything for an hour, and that is no silence. When the way dies the next check for consent finds it. */
    @Test
    fun anApplicationThatSendsNothingHearsNothingUntilTheWayDies() =
        sessionTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            p.connect()
            val heard = watch(p.alice)
            delay(3_600_000)
            assertEquals(1, heard.size, "$heard")
            for (phase in 0L until 6_000L step 700L) {
                delay(20_000 + phase)
                val at = currentTime
                val drops = net.net.dropRule
                net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
                delay(12_000)
                val told = heard.silences().last().at - at
                assertTrue(told in 4_000..11_000, "$phase: told after $told")
                net.net.dropRule = drops
                delay(5_000)
                assertIs<PeerConnectionState.Connected>(p.alice.connectionState.value)
            }
        }

    /** Answers that take nine seconds are answers: once that was measured, nothing is told. */
    @Test
    fun aSlowNetworkIsNoSilence() =
        sessionTest {
            for (oneWay in listOf(3_000L, 4_500L)) {
                val world = RoamWorld(this, hearing = Hearing.Nothing)
                world.connected()
                world.net.net.latencyNanos = oneWay * 1_000_000
                delay(60_000)
                val heard = watch(world.phone.pc)
                val peers = watch(world.peer.pc)
                // The first and the last minute with the data going, in between only the questions: what is measured is that they are answered.
                world.quiet(600_000, lead = 60_000)
                assertEquals(emptyList(), heard.silences() + peers.silences())
            }
        }

    /** The data goes over to the second way in the moment in which the first counts as silent: there is nothing to tell but the other path. */
    @Test
    fun whereASecondWayIsReadyOnlyTheOtherPathIsTold() =
        sessionTest {
            val world = RoamWorld(this, hearing = Hearing.Nothing, second = SecondRoute.Ready)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.connected()
            val heard = watch(world.phone.pc)
            world.dies(MOBILE)
            delay(20_000)
            assertEquals(emptyList(), heard.silences())
            assertEquals(WIFI, world.phone.local())
        }

    /** Silent, then lost when consent is over, and over after two minutes more unless the application has said otherwise. */
    @Test
    fun aPeerThatIsGoneIsSilentThenLostThenOver() =
        sessionTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            p.connect()
            val heard = watch(p.alice)
            delay(10_000)
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
            delay(200_000)
            val after = heard.drop(1)
            assertIs<PeerConnectionState.NotAnswering>(after[0].state, "$after")
            val lost = after.first { it.state is PeerConnectionState.Lost }.at
            val over = after.first { it.state is PeerConnectionState.Failed }.at
            assertEquals(120_000, over - lost)
        }
}

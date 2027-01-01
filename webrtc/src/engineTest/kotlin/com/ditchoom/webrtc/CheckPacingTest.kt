package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How often the sessions of one [WebRtc] start a connectivity check, from what the descriptions say. Every datagram is lost. */
class CheckPacingTest {
    private class World(
        test: TestScope,
    ) {
        /** When each of alice's addresses was first checked from, in milliseconds. */
        val first = LinkedHashMap<Int, Long>()
        val net: VirtualIceNetwork =
            test.testNet().also {
                it.net.dropRule =
                    VirtualDatagramNet.DropRule { from, _, _ ->
                        val source = from.toTransportAddress()
                        if (source.ip == addressOf(ALICE, 0).ip) first.getOrPut(source.port.toInt()) { test.currentTime }
                        true
                    }
            }
        private var nextPort = 4000
        val alice = on(test, ALICE, ends = 4)
        val bob = on(test, BOB, ends = 1)

        private fun on(
            test: TestScope,
            ip: String,
            ends: Int,
        ): WebRtc =
            webRtcIn(
                net.hostAt(addressOf(ip, 0).ip),
                test.backgroundScope,
                { _, _, _ -> IceGatheringPolicy { GatherPlan((1..ends).map { addressOf(ip, nextPort++) }) } },
            )
    }

    /** Alice offers in a session of its own; [answer] is what she reads of bob's answer. */
    private suspend fun World.session(
        test: TestScope,
        answer: (String) -> String = { it },
    ) {
        val a = alice.peerConnection().orFail()
        val b = bob.peerConnection().orFail()
        a.createDataChannel("chat").orFail()
        test.backgroundScope.launch { for (c in b.localIceCandidates) a.addIceCandidate(c).orFail() }
        val offer = a.setLocalDescription().orFail()
        assertEquals(
            "a=ice-pacing:20",
            offer.sdp
                .substringBefore("m=")
                .lines()
                .single { "pacing" in it }
                .trim(),
        )
        b.setRemoteDescription(offer).orFail()
        val answered = b.setLocalDescription().orFail()
        a.setRemoteDescription(Description.Answer(answer(answered.sdp))).orFail()
        test.runCurrent()
    }

    private fun intervals(answer: (String) -> String): List<Long> {
        val seen = ArrayList<Long>()
        sessionTest {
            val world = World(this)
            world.session(this, answer)
            advanceTimeBy(2_000)
            seen += world.first.values.zipWithNext { a, b -> b - a }
        }
        return seen
    }

    @Test
    fun twoOfOursCheckEveryTwentyMilliseconds() = assertEquals(listOf(20L, 20L, 20L), intervals { it })

    @Test
    fun aPeerThatSaysNothingIsCheckedEveryFifty() =
        assertEquals(listOf(50L, 50L, 50L), intervals { sdp -> sdp.replace("a=ice-pacing:20\r\n", "") })

    @Test
    fun aPeerThatWantsItSlowerGetsIt() =
        assertEquals(listOf(100L, 100L, 100L), intervals { sdp -> sdp.replace("a=ice-pacing:20", "a=ice-pacing:100") })

    @Test
    fun theSessionsOfOneWebRtcShareOneLimit() =
        sessionTest {
            val world = World(this)
            repeat(10) { world.session(this) }
            advanceTimeBy(2_000)
            val times = world.first.values.sorted()
            assertEquals(40, times.size)
            assertTrue(times.zipWithNext { a, b -> b - a }.all { it >= 5 }, "$times")
        }
}

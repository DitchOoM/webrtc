@file:OptIn(InternalLinkLoopApi::class)

package com.ditchoom.webrtc

import com.ditchoom.io.datagram.InternalLinkLoopApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An address the host has and cannot use yet: a system looks for one to two seconds whether another host has a new IPv6 address, and lets no socket open
 * at it meanwhile (RFC 4862 section 5.4). It counts all the same, without a restart where the peer can still be told, and with one more where it cannot.
 */
class OpensLaterTest {
    private fun TestScope.wifiOpensAfter(
        world: RoamWorld,
        millis: Long,
    ) {
        val from = currentTime + millis
        world.net.refuses = { it.ip == addressOf(WIFI, 0).ip && currentTime < from }
    }

    /** Whatever the monitor tells: the system's own, and an application's that knows addresses only. */
    @Test
    fun besideAPairThatWorksItIsToldAsSoonAsItOpens() =
        sessionTest {
            for (hearing in listOf(Hearing.All, Hearing.Addresses)) {
                val world = RoamWorld(this, hearing = hearing)
                world.connected()
                val at = currentTime
                wifiOpensAfter(world, 1_790)
                world.phone.addresses.value = listOf(MOBILE, WIFI)
                delay(4_000)
                assertEquals(listOf(MOBILE, MOBILE, WIFI), world.phone.toldOf(at))
                assertEquals(2, world.phone.asked.size, "for the network, and for the address: ${world.phone.asked.map { it - at }}")
                assertEquals(MOBILE, world.phone.local())
                // So it is there when it is needed, and nobody is asked again.
                delay(60_000)
                assertEquals(2, world.phone.asked.size)
                assertTrue(world.phone.longestSilence(at) <= 300)
                world.phone.nothingAfterTheEnd()
                world.nothingLostOrTwice()
            }
        }

    /** The system goes over to it: the data follows when it can be used. */
    @Test
    fun theDataMovesToItWhenItIsTheDefault() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            wifiOpensAfter(world, 1_790)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(4_000)
            assertEquals(WIFI, world.phone.local())
            delay(20_000)
            assertEquals(2, world.phone.asked.size, "${world.phone.asked.map { it - at }}")
            assertTrue(world.phone.longestSilence(at) <= 300)
            world.nothingLostOrTwice()
        }

    @Test
    fun asTheOnlyNetworkAfterAnOutageItTakesOneRestart() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            world.dies(MOBILE)
            world.phone.noDefault()
            world.phone.addresses.value = emptyList()
            delay(2_000)
            val at = currentTime
            val before = world.phone.asked.size
            wifiOpensAfter(world, 1_000)
            world.phone.addresses.value = listOf(WIFI)
            world.phone.pc.connectionState
                .first { it is PeerConnectionState.Connected && world.phone.local() == WIFI }
            assertTrue(currentTime - at <= 1_500, "after ${currentTime - at} ms")
            delay(20_000)
            assertEquals(before + 1, world.phone.asked.size, "${world.phone.asked.map { it - at }}")
            world.nothingLostOrTwice()
        }

    /** The first address leads nowhere, and the exchange is the first: the peer hears of the other one in it, and nobody offers again. */
    @Test
    fun inTheFirstExchangeItIsTrickled() =
        sessionTest {
            val world = RoamWorld(this, stun = listOf(addressOf("10.0.9.1", 3478)))
            world.dies(MOBILE)
            world.begins()
            delay(1_000)
            val asked = world.phone.asked.size
            val at = currentTime
            wifiOpensAfter(world, 1_000)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.pc.connectionState
                .first { it is PeerConnectionState.Connected }
            assertTrue(currentTime - at <= 1_700, "after ${currentTime - at} ms")
            assertEquals(asked, world.phone.asked.size)
        }

    /** The connection ends while an address is waited for: nothing is opened after that. */
    @Test
    fun nothingIsTriedAfterTheEnd() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            var tried = 0
            world.net.refuses = { it.ip == addressOf(WIFI, 0).ip && ++tried > 0 }
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            delay(700)
            assertTrue(tried > 0)
            world.phone.pc.close()
            val then = tried
            delay(20_000)
            assertEquals(then, tried)
        }
}

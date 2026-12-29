package com.ditchoom.webrtc

import com.ditchoom.network.NetworkKind
import com.ditchoom.webrtc.ice.SecondRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A phone on two networks, both of which reach the peer. The one that carries the data dies, and the application's signalling with it. */
class SecondRouteTest {
    private suspend fun TestScope.onBoth(
        phoneOffers: Boolean,
        second: SecondRoute = SecondRoute.Ready,
        hearing: Hearing = Hearing.All,
    ): RoamWorld {
        val world = RoamWorld(this, phoneOffers = phoneOffers, hearing = hearing, second = second)
        world.phone.addresses.value = listOf(MOBILE, WIFI)
        world.connected()
        world.signalsPass.value = false
        return world
    }

    private fun RoamWorld.silences(since: Long) = listOf(phone, peer).map { it.longestSilence(since) }

    /** The address goes: the data leaves by the other network with the next datagram. The peer goes over when it sees that, whichever side nominates. */
    @Test
    fun anAddressThatGoesIsLeftAtOnceWithoutAnOffer() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                val world = onBoth(phoneOffers)
                val at = currentTime
                world.dies(MOBILE)
                world.phone.addresses.value = listOf(WIFI)
                delay(20_000)
                val (toPhone, toPeer) = world.silences(at)
                assertTrue(toPeer <= 400, "$phoneOffers: to the peer $toPeer")
                assertTrue(toPhone <= 2_500, "$phoneOffers: to the phone $toPhone")
                assertEquals(listOf(WIFI), world.rodeSince(currentTime - 5_000))
                world.nothingLostOrTwice()
            }
        }

    /** As on a phone: the other network came while the first one carried, so the peer heard of it in a restart that left the data where it was. */
    @Test
    fun aNetworkThatCameLaterIsReadyToo() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                // After 30 seconds the peer's own consent on it is over, as it asks nothing there: it has to ask again before it can send.
                for (after in listOf(10_000L, 45_000L)) {
                    val world = RoamWorld(this, phoneOffers = phoneOffers)
                    world.connected()
                    world.phone.addresses.value = listOf(MOBILE, WIFI)
                    delay(after)
                    assertEquals(MOBILE, world.phone.local())
                    world.signalsPass.value = false
                    val at = currentTime
                    world.dies(MOBILE)
                    world.phone.addresses.value = listOf(WIFI)
                    delay(20_000)
                    val (toPhone, toPeer) = world.silences(at)
                    assertTrue(toPeer <= 400, "$phoneOffers, $after: to the peer $toPeer")
                    assertTrue(toPhone <= 2_500, "$phoneOffers, $after: to the phone $toPhone")
                    world.nothingLostOrTwice()
                }
            }
        }

    /** Nobody says that the network is dead. Four questions without an answer do, and by then the second one has answered. */
    @Test
    fun aNetworkThatDiesInSilenceIsLeftWithoutAnOffer() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                val world = onBoth(phoneOffers, hearing = Hearing.Nothing)
                val at = currentTime
                world.dies(MOBILE)
                delay(30_000)
                for (silence in world.silences(at)) assertTrue(silence <= 6_500, "$phoneOffers: ${world.silences(at)}")
                assertEquals(listOf(WIFI), world.rodeSince(currentTime - 5_000))
                assertEquals(1, world.phone.asked.size, "for a peer that does not follow, and for another second way")
                world.nothingLostOrTwice()
            }
        }

    /** The same without a second one: the data waits for the offer, however long that takes. */
    @Test
    fun withoutASecondRouteItWaitsForTheOffer() =
        sessionTest {
            val world = onBoth(phoneOffers = true, second = SecondRoute.None)
            assertEquals(1, world.phone.ends.size)
            val at = currentTime
            world.dies(MOBILE)
            world.phone.addresses.value = listOf(WIFI)
            delay(20_000)
            for (silence in world.silences(at)) assertTrue(silence >= 19_000, "${world.silences(at)}")
            world.signalsPass.value = true
            delay(5_000)
            assertEquals(WIFI, world.phone.local())
        }

    /** Both are dead for a while: neither is better, so the data stays where it is and no offer is made for it before the silence counts. */
    @Test
    fun aShortSilenceOfBothNetworksMovesNothing() =
        sessionTest {
            val world = onBoth(phoneOffers = true, hearing = Hearing.Nothing)
            repeat(5) {
                world.isDark = true
                delay(2_400)
                world.isDark = false
                delay(9_000)
            }
            assertEquals(MOBILE, world.phone.local())
            assertEquals(emptyList(), world.phone.asked)
            world.nothingLostOrTwice()
        }

    /** The address goes while the second way is just being asked whether it answers, at one of these moments. Nothing of that check stays when all is closed. */
    @Test
    fun theDataMayComeWhileTheSecondWayIsBeingAsked() {
        for (later in 0L..24_000L step 1_500L) {
            sessionTest {
                val world = onBoth(phoneOffers = true)
                world.net.net.latencyNanos = 1_000L * 1_000_000
                delay(60_000 + later) // by then both ways have been measured anew
                world.phone.addresses.value = listOf(WIFI)
                delay(20_000)
                assertEquals(listOf(WIFI), world.rodeSince(currentTime - 5_000), "$later")
            }
        }
    }

    /** What the user has put into a VPN stays there: while one is the default network no way beside it is kept ready. When it goes there is a second way again. */
    @Test
    fun besideAVpnNoSecondWayIsKept() =
        sessionTest {
            val world = onBoth(phoneOffers = true)
            assertEquals(
                listOf(MOBILE, WIFI),
                world.phone.ends
                    .map { "${it.ip}" }
                    .sorted(),
            )
            world.signalsPass.value = true
            world.phone.addresses.value = listOf(MOBILE, WIFI, VPN)
            world.phone.defaultIs("vpn", VPN, kind = NetworkKind.Vpn())
            delay(30_000)
            assertEquals(VPN, world.phone.local())
            assertEquals(listOf(VPN), world.phone.ends.map { "${it.ip}" })
            world.checks.clear()
            delay(120_000)
            assertEquals(setOf(VPN, BOB), world.checks.keys)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs(MOBILE, MOBILE)
            delay(30_000)
            assertEquals(
                listOf(MOBILE, WIFI),
                world.phone.ends
                    .map { "${it.ip}" }
                    .sorted(),
            )
        }

    /**
     * A VPN comes up during a call, as the system's own monitor tells it: the addresses beside it are gone. From that moment nothing leaves by them, data and
     * questions alike, though their sockets still work; and the call goes on through the VPN as soon as an offer was answered.
     */
    @Test
    fun aVpnThatComesUpTakesTheCallAlong() =
        sessionTest {
            val world = onBoth(phoneOffers = true)
            world.signalsPass.value = true
            world.checks.clear()
            val began = currentTime
            world.net.mayStand = { "${it.ip}" !in listOf(MOBILE, WIFI) }
            world.phone.addresses.value = listOf(VPN)
            world.phone.defaultIs("vpn", VPN, kind = NetworkKind.Vpn())
            delay(30_000)
            assertEquals(setOf(VPN, BOB), world.checks.keys)
            assertEquals(listOf(VPN), world.phone.ends.map { "${it.ip}" })
            val silence = maxOf(world.phone.longestSilence(began), world.peer.longestSilence(began))
            assertTrue(silence < 2_000, "$silence ms")
        }

    /** What it costs: a question every 20 to 25 seconds, from the side that has two networks. */
    @Test
    fun anHourOfASecondRouteIsLessThanTwoHundredQuestions() =
        sessionTest {
            val world = onBoth(phoneOffers = true)
            world.checks.clear()
            delay(3_600_000)
            val asked = world.checks[WIFI] ?: 0
            assertTrue(asked in 144..180, "$asked questions")
            assertEquals(
                listOf(MOBILE, WIFI),
                world.phone.ends
                    .map { "${it.ip}" }
                    .sorted(),
            )
            assertEquals(1, world.peer.ends.size)
        }

    private companion object {
        const val VPN = "10.0.1.50"
    }
}

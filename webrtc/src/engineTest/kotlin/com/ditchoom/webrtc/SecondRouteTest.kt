package com.ditchoom.webrtc

import com.ditchoom.network.NetworkKind
import com.ditchoom.webrtc.ice.SecondRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** A phone on two networks, both of which reach the peer. The one that carries the data dies, and the application's signalling with it. */
class SecondRouteTest {
    private suspend fun TestScope.onBoth(
        phoneOffers: Boolean,
        second: SecondRoute = SecondRoute.Ready,
        hearing: Hearing = Hearing.All,
        patience: Duration = 10.minutes,
    ): RoamWorld {
        val world = RoamWorld(this, phoneOffers = phoneOffers, hearing = hearing, second = second, patience = patience)
        world.phone.addresses.value = listOf(MOBILE, WIFI)
        world.connected(quietly = true)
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
                world.checks.clear()
                delay(20_000)
                val (toPhone, toPeer) = world.silences(at)
                assertTrue(toPeer <= 400, "$phoneOffers: to the peer $toPeer")
                assertTrue(toPhone <= 2_500, "$phoneOffers: to the phone $toPhone")
                assertEquals(listOf(WIFI), world.rodeSince(currentTime - 5_000))
                world.quiet(120_000)
                assertEquals(setOf(WIFI, BOB), world.checks.keys, "nothing is asked of an address that is gone")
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
                    world.connected(quietly = true)
                    world.phone.addresses.value = listOf(MOBILE, WIFI)
                    world.quiet(after)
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

    /** A phone comes home: the Wi-Fi is seen beside mobile first, and then it is the default network. Mobile is the second way while it lasts. */
    @Test
    fun besideANetworkThatBecameTheDefaultThereIsASecondWay() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                val world = RoamWorld(this, phoneOffers = phoneOffers)
                world.connected(quietly = true)
                world.phone.addresses.value = listOf(MOBILE, WIFI)
                world.quiet(10_000)
                world.phone.defaultIs(WIFI, WIFI)
                world.quiet(20_000)
                assertEquals(WIFI, world.phone.local())
                world.signalsPass.value = false
                val at = currentTime
                world.dies(WIFI)
                world.phone.addresses.value = listOf(MOBILE)
                delay(20_000)
                val (toPhone, toPeer) = world.silences(at)
                assertTrue(toPeer <= 400, "$phoneOffers: to the peer $toPeer")
                assertTrue(toPhone <= 2_500, "$phoneOffers: to the phone $toPhone")
                world.nothingLostOrTwice()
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

    /**
     * An answer takes 3 or 6 seconds. Both ways are nominated then, because the choice does not wait that long, so none is left over to close: a second one is
     * kept ready all the same.
     */
    @Test
    fun aSlowNetworkHasASecondWayToo() =
        sessionTest {
            for ((phoneOffers, way) in listOf(true to 1_500L, false to 3_000L)) {
                val world = RoamWorld(this, phoneOffers = phoneOffers)
                world.connected()
                world.net.net.latencyNanos = way * 1_000_000
                world.signalling = way
                world.phone.addresses.value = listOf(MOBILE, WIFI)
                delay(60_000)
                // The network comes back after the first move, is told to the peer again, and is the second way then.
                repeat(2) { move ->
                    world.signalsPass.value = false
                    val used = world.phone.local()
                    val at = currentTime
                    world.dies(used)
                    world.phone.addresses.value = listOf(MOBILE, WIFI) - used
                    delay(60_000) // its end is closed by then
                    val (toPhone, toPeer) = world.silences(at)
                    assertTrue(toPeer <= 400, "$way ms, move $move: to the peer $toPeer")
                    // Our data is there one way later, the peer's pair has the time of an answer and a half, and its data takes one way too.
                    assertTrue(toPhone <= 5 * way + 1_000, "$way ms, move $move: to the phone $toPhone")
                    world.lives(used)
                    world.phone.addresses.value = listOf(MOBILE, WIFI)
                    world.signalsPass.value = true
                    delay(60_000)
                }
                world.nothingLostOrTwice()
            }
        }

    /** The second way was dead for three minutes, and nobody said so, nor that it is back. Then the first one dies, and the signalling with it. */
    @Test
    fun aSecondWayThatWasDeadForAWhileIsOneAgain() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                val world = onBoth(phoneOffers, hearing = Hearing.Nothing)
                world.dies(WIFI)
                world.quiet(180_000)
                world.lives(WIFI)
                world.quiet(75_000)
                val at = currentTime
                world.dies(MOBILE)
                delay(30_000)
                for (silence in world.silences(at)) assertTrue(silence <= 6_500, "$phoneOffers: ${world.silences(at)}")
                assertEquals(listOf(WIFI), world.rodeSince(currentTime - 5_000))
                world.nothingLostOrTwice()
            }
        }

    /** The way that was left is the second one from then on, without an offer: it takes the data back when the other one dies. */
    @Test
    fun theWayThatWasLeftIsTheSecondOne() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                val world = onBoth(phoneOffers, hearing = Hearing.Nothing)
                var used = MOBILE
                repeat(4) {
                    val at = currentTime
                    world.dies(used)
                    used = if (used == MOBILE) WIFI else MOBILE
                    delay(30_000)
                    for (silence in world.silences(at)) assertTrue(silence <= 6_500, "$phoneOffers, move $it: ${world.silences(at)}")
                    assertEquals(listOf(used), world.rodeSince(currentTime - 5_000))
                    world.quiet(60_000) // 90 s after the death, as it was
                    world.lives(MOBILE)
                    world.lives(WIFI)
                    world.quiet(75_000)
                }
                world.nothingLostOrTwice()
            }
        }

    /**
     * Three networks, of which the one that is asked first as the second way leads nowhere, whether it has worked before or not. The third one is not closed
     * before that is known, and has its turn then.
     */
    @Test
    fun aSecondWayThatNeverAnswersMakesRoomForTheNextOne() =
        sessionTest {
            for ((dead, worked) in listOf(WIFI to false, LAN to false, WIFI to true, LAN to true)) {
                val world = RoamWorld(this)
                world.connected(quietly = true)
                if (!worked) world.dies(dead)
                world.phone.addresses.value = listOf(MOBILE, WIFI, LAN)
                world.quiet(20_000)
                if (worked) {
                    world.dies(dead)
                    world.phone.pc.restartIce()
                }
                world.quiet(120_000)
                assertEquals(MOBILE, world.phone.local())
                world.signalsPass.value = false
                val at = currentTime
                world.dies(MOBILE)
                world.phone.addresses.value = listOf(WIFI, LAN)
                delay(20_000)
                val (toPhone, toPeer) = world.silences(at)
                assertTrue(toPeer <= 400, "$dead is dead: to the peer $toPeer")
                assertTrue(toPhone <= 2_500, "$dead is dead: to the phone $toPhone")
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
    private fun theDataMayComeWhileTheSecondWayIsBeingAsked(part: Int) {
        for ((i, later) in (0L..24_000L step 1_500L).withIndex()) {
            if (i % ASKED_PARTS != part) continue
            sessionTest {
                val world = onBoth(phoneOffers = true)
                world.net.net.latencyNanos = 1_000L * 1_000_000
                world.quiet(60_000 + later - 3_000) // by then both ways have been measured anew
                delay(3_000)
                world.phone.addresses.value = listOf(WIFI)
                delay(20_000)
                assertEquals(listOf(WIFI), world.rodeSince(currentTime - 5_000), "$later")
            }
        }
    }

    // In three parts, of every third moment each.
    @Test
    fun theDataMayComeWhileTheSecondWayIsBeingAsked0() = theDataMayComeWhileTheSecondWayIsBeingAsked(0)

    @Test
    fun theDataMayComeWhileTheSecondWayIsBeingAsked1() = theDataMayComeWhileTheSecondWayIsBeingAsked(1)

    @Test
    fun theDataMayComeWhileTheSecondWayIsBeingAsked2() = theDataMayComeWhileTheSecondWayIsBeingAsked(2)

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
            world.quiet(30_000)
            assertEquals(VPN, world.phone.local())
            assertEquals(listOf(VPN), world.phone.ends.map { "${it.ip}" })
            world.checks.clear()
            world.quiet(120_000)
            assertEquals(setOf(VPN, BOB), world.checks.keys)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs(MOBILE, MOBILE)
            world.quiet(30_000)
            assertEquals(
                listOf(MOBILE, WIFI),
                world.phone.ends
                    .map { "${it.ip}" }
                    .sorted(),
            )
        }

    /** A VPN comes up, as the system's own monitor tells it: the addresses beside it are gone from what may be used, and their sockets still work. */
    private fun RoamWorld.vpnComesUp() {
        phone.addresses.value = listOf(VPN)
        phone.defaultIs("vpn", VPN, kind = NetworkKind.Vpn())
    }

    /** The call goes on where it is, without a pause, until an offer was answered, and then through the VPN. */
    @Test
    fun aVpnThatComesUpTakesTheCallAlong() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                val world = onBoth(phoneOffers)
                world.signalsPass.value = true
                val began = currentTime
                world.vpnComesUp()
                delay(30_000)
                assertEquals(listOf(VPN), world.phone.ends.map { "${it.ip}" })
                assertEquals(listOf(VPN), world.rodeSince(currentTime - 5_000))
                for (silence in world.silences(began)) assertTrue(silence <= 400, "$phoneOffers: ${world.silences(began)}")
                world.nothingLostOrTwice()
            }
        }

    /** Nobody answers the offer, or no pair in the VPN works: what runs is not ended and not silent, and no other socket opens beside the VPN. */
    @Test
    fun aCallGoesOnBesideAVpnThatItCannotUse() =
        sessionTest {
            for (signals in listOf(true, false)) {
                // A minute of patience, and then two of them passed: what ends a call that nobody can carry on is not a longer wait than that.
                val world = onBoth(phoneOffers = true, patience = 1.minutes)
                world.signalsPass.value = signals
                world.dies(VPN)
                val opened = world.net.everOpened.size
                val began = currentTime
                world.vpnComesUp()
                delay(150_000)
                assertEquals(listOf(MOBILE), world.rodeSince(began), "signals $signals")
                for (silence in world.silences(began)) assertTrue(silence <= 400, "signals $signals: ${world.silences(began)}")
                assertEquals(
                    emptyList(),
                    world.net.everOpened
                        .drop(opened)
                        .map { "${it.ip}" }
                        .filter { it == MOBILE || it == WIFI },
                )
                world.nothingLostOrTwice()
                // And as soon as one works the call goes there.
                world.signalsPass.value = true
                world.lives(VPN)
                delay(60_000)
                assertEquals(VPN, world.phone.local(), "signals $signals")
            }
        }

    /**
     * The peer closes while our last messages are on their way. The old way works, so it is over for us when they are acknowledged, a round trip after the last
     * of them, and not before because the last restart found no other way.
     */
    @Test
    fun theGoodbyeOverTheOldWayIsHeardToItsEnd() =
        sessionTest {
            val world = onBoth(phoneOffers = true)
            world.signalsPass.value = true
            world.dies(VPN)
            world.net.net.latencyNanos = 500L * 1_000_000
            world.vpnComesUp()
            val state = world.phone.pc.connectionState
            do {
                delay(10_000)
                state.first { it is PeerConnectionState.Connected }
                delay(200) // the next restart is not asked for at once
            } while (state.value !is PeerConnectionState.Connected)
            world.signalsPass.value = false
            backgroundScope.launch { world.peer.pc.close() }
            assertEquals(PeerConnectionState.Closed(Side.Peer), state.first { it is PeerConnectionState.Closed })
            assertTrue(currentTime - world.phone.lastSaid >= 1_000, "over ${currentTime - world.phone.lastSaid} ms after the last message")
        }

    /** A search that finds nothing takes about 40 s, so without a pause there are 91 an hour; 61 with it. The wait for the next one begins at its end. */
    @Test
    fun besideAVpnThatLeadsNowhereASearchIsFollowedByAWait() =
        sessionTest {
            val world = onBoth(phoneOffers = true)
            world.dies(VPN)
            world.signalsPass.value = true
            world.phone.asked.clear()
            world.vpnComesUp()
            world.quiet(3_600_000)
            assertTrue(world.phone.asked.size in 20..75, "${world.phone.asked.size} offers")
        }

    /** What it costs: a question every 20 to 25 seconds, from the side that has two networks. */
    @Test
    fun anHourOfASecondRouteIsLessThanTwoHundredQuestions() =
        sessionTest {
            val world = onBoth(phoneOffers = true)
            world.checks.clear()
            world.quiet(3_600_000)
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

    /** Of two that have worked and lead nowhere now one is tried on, and the other is closed. One that never worked is not tried again. */
    @Test
    fun ofTheDeadWaysOneThatHasWorkedIsTriedOn() =
        sessionTest {
            for (once in listOf(true, false)) {
                val world = RoamWorld(this)
                if (!once) listOf(WIFI, LAN).forEach(world::dies)
                world.connected(quietly = true)
                world.phone.addresses.value = listOf(MOBILE, WIFI, LAN)
                delay(10_000)
                listOf(WIFI, LAN).forEach(world::dies)
                if (once) world.phone.pc.restartIce()
                world.quiet(180_000)
                val ends = world.phone.ends.map { "${it.ip}" }
                assertEquals(if (once) 2 else 1, ends.size, "$ends")
                assertTrue(MOBILE in ends)
            }
        }

    /** One that leads nowhere costs no more than one that answers. */
    @Test
    fun anHourOfADeadSecondRouteIsLessThanTwoHundredQuestionsToo() =
        sessionTest {
            val world = onBoth(phoneOffers = true, hearing = Hearing.Nothing)
            world.dies(WIFI)
            world.quiet(90_000)
            world.checks.clear()
            world.quiet(3_600_000)
            val asked = world.checks[WIFI] ?: 0
            assertTrue(asked in 120..200, "$asked questions")
            assertEquals(emptyList(), world.phone.asked)
        }

    private companion object {
        const val ASKED_PARTS = 3
        const val VPN = "10.0.1.50"
        const val LAN = "10.0.1.70"
    }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.NetworkId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A network that comes gets candidates at once, also beside one that works, and one that goes loses them. While a generation may still tell the peer of
 * candidates they are trickled in it, and after that an ICE restart brings them (RFC 8838 section 13). The data stays where it is.
 */
class GatherOnEveryNetworkTest {
    private val silentStun = listOf(addressOf("10.0.9.1", 3478))

    private fun RoamWorld.isWell(since: Long) {
        for (h in listOf(phone, peer)) {
            assertTrue(h.longestSilence(since) <= 300, "silent for ${h.longestSilence(since)} ms")
            h.nothingAfterTheEnd()
        }
        nothingLostOrTwice()
    }

    /** Mobile comes up beside a Wi-Fi that works, and the system goes on sending by Wi-Fi. (The names of the addresses are the other way round here.) */
    @Test
    fun aNetworkThatComesBesideAHealthyOneIsToldAtOnceAndTheDataStays() =
        sessionTest {
            for (phoneOffers in listOf(true, false)) {
                for (hearing in listOf(Hearing.All, Hearing.Addresses)) {
                    val world = RoamWorld(this, phoneOffers, hearing = hearing)
                    world.connected()
                    val at = currentTime
                    world.phone.addresses.value = listOf(MOBILE, WIFI)
                    delay(world.signalling + 1)
                    assertEquals(listOf(at), world.phone.asked)
                    assertEquals(listOf(MOBILE, WIFI), world.phone.toldOf(at))
                    delay(60_000)
                    assertEquals(MOBILE, world.phone.local())
                    assertEquals(listOf(MOBILE), world.rodeSince(at))
                    assertEquals(1, world.phone.asked.size, "one exchange for one network")
                    world.isWell(at)
                    assertEquals(setOf(MOBILE, WIFI), ipsOf(world.phone.ends))
                    assertEquals(2, world.phone.ends.size, "${world.phone.ends}")
                }
            }
        }

    /** The same network has another address beside the first one: that is a candidate as well. */
    @Test
    fun aSecondAddressIsToldToo() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            delay(20_000)
            val later = currentTime
            world.phone.addresses.value = listOf(MOBILE, WIFI, WIFI_2)
            delay(20_000)
            assertEquals(listOf(MOBILE, WIFI, WIFI_2), world.phone.toldOf(later))
            assertEquals(MOBILE, world.phone.local())
            world.isWell(at)
        }

    /**
     * The pair in use is on one of two addresses of its network, and another network comes. The restart for it leaves the data on the network it is on, by its
     * other address where the first one takes no new socket.
     */
    @Test
    fun theDataStaysOnItsNetworkAndNotOnlyOnItsAddress() =
        sessionTest {
            for (own in listOf(true, false)) {
                val world = RoamWorld(this, hearing = Hearing.Addresses)
                world.networkOf = { if (it == WIFI) NetworkId("wifi") else NetworkId("mobile") }
                world.phone.addresses.value = listOf(MOBILE, WIFI_2)
                world.connected()
                val at = currentTime
                if (!own) world.net.refuses = { it.ip == addressOf(MOBILE, 0).ip }
                world.phone.addresses.value = listOf(WIFI, MOBILE, WIFI_2)
                delay(1_000)
                delay(10_000)
                assertEquals(1, world.phone.asked.size)
                assertEquals(if (own) MOBILE else WIFI_2, world.phone.local())
                world.isWell(at)
            }
        }

    /** The first exchange is not over and a server has not answered yet, so the generation is open: no second offer. */
    @Test
    fun whileTheFirstPairIsLookedForItIsTrickled() =
        sessionTest {
            val world = RoamWorld(this, stun = silentStun)
            world.dies(MOBILE)
            world.begins()
            delay(1_000)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.pc.connectionState
                .first { it is PeerConnectionState.Connected }
            assertTrue(currentTime <= 1_500, "after $currentTime")
            assertEquals(1, world.phone.asked.size + world.peer.asked.size)
            assertEquals(WIFI, world.phone.local())
            assertEquals(listOf(MOBILE, WIFI), world.phone.toldOf())
            delay(5_000)
            world.phone.nothingAfterTheEnd()
        }

    /** As a phone comes back: its first address leads nowhere, and the one that does comes 300 ms later. */
    @Test
    fun whatComesDuringARestartIsTrickledIntoIt() =
        sessionTest {
            for (comes in listOf(10L, 60L, 300L, 1_000L)) {
                val world = RoamWorld(this, stun = silentStun)
                world.connected()
                val at = currentTime
                world.dies(MOBILE)
                world.dies(WIFI)
                world.phone.noDefault()
                world.phone.addresses.value = listOf(WIFI)
                delay(comes)
                world.phone.addresses.value = listOf(WIFI, WIFI_2)
                delay(20_000)
                assertEquals(WIFI_2, world.phone.local(), "$comes")
                assertEquals(1, world.phone.asked.size, "$comes: ${world.phone.asked.map { it - at }}")
                val silence = world.phone.longestSilence(at)
                assertTrue(silence <= comes + 700, "$comes: silent for $silence ms")
                world.nothingLostOrTwice()
                world.phone.nothingAfterTheEnd()
            }
        }

    /**
     * The search goes on for a network that leads nowhere when another one comes, too late to be told in it, and the application takes eight seconds to make
     * the offer that is asked for. It is asked for once, so what comes after that is offered at once and not after the longest pause.
     */
    @Test
    fun anApplicationThatIsSlowToOfferIsAskedOnce() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            world.dies(MOBILE)
            world.dies(WIFI)
            world.phone.addresses.value = listOf(WIFI)
            delay(3_000)
            world.offerTakes = 8_000
            world.phone.addresses.value = listOf(WIFI, WIFI_2)
            delay(20_000)
            assertEquals(WIFI_2, world.phone.local())
            assertEquals(2, world.phone.asked.size)
            world.offerTakes = 0
            val at = currentTime
            world.phone.addresses.value = listOf(WIFI, WIFI_2, "10.0.1.70")
            delay(40_000)
            assertEquals(
                listOf(0L),
                world.phone.asked
                    .drop(2)
                    .map { it - at },
            )
        }

    /** The restart begins on no network at all, and the first one that comes is told in it. */
    @Test
    fun aRestartThatBeganOnNoNetworkGetsTheFirstThatComes() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            val at = currentTime
            world.dies(MOBILE)
            world.phone.addresses.value = emptyList()
            world.phone.pc.restartIce()
            delay(1_000)
            assertEquals(emptyList(), world.phone.toldOf(at))
            world.phone.addresses.value = listOf(WIFI)
            delay(1_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(1, world.phone.asked.size, "${world.phone.asked.map { it - at }}")
            world.nothingLostOrTwice()
        }

    @Test
    fun aNetworkThatGoesTakesItsEndsWithIt() =
        sessionTest {
            val world = RoamWorld(this, stun = silentStun)
            world.isDark = true
            world.begins()
            delay(500)
            world.phone.addresses.value = listOf(MOBILE, WIFI, WIFI_2)
            delay(100)
            assertEquals(3, world.phone.ends.size)
            world.phone.addresses.value = listOf(MOBILE, WIFI_2)
            delay(100)
            assertEquals(setOf(MOBILE, WIFI_2), ipsOf(world.phone.ends))
            world.phone.addresses.value = listOf(MOBILE)
            delay(100)
            assertEquals(setOf(MOBILE), ipsOf(world.phone.ends))
            // The system's word is a hint: the last end stays, and the peer may still answer there.
            world.phone.addresses.value = emptyList()
            delay(100)
            assertEquals(setOf(MOBILE), ipsOf(world.phone.ends))
            world.isDark = false
            world.phone.pc.connectionState
                .first { it is PeerConnectionState.Connected }
        }

    /** The address under the data goes and nothing else is there: nothing is closed, and the data goes on if it can. */
    @Test
    fun theEndThatCarriesTheDataIsNotClosedOnAHint() =
        sessionTest {
            val world = RoamWorld(this, stun = silentStun)
            world.connected()
            val at = currentTime
            world.phone.addresses.value = emptyList()
            delay(20_000)
            world.phone.addresses.value = listOf(MOBILE)
            delay(20_000)
            assertEquals(listOf(MOBILE), world.rodeSince(at))
            world.isWell(at)
        }

    /** A network that comes and goes four times a second for a minute, in a generation that is open and beside a pair that works. */
    @Test
    fun aFlappingNetworkCostsABoundedNumberOfSocketsCandidatesAndExchanges() =
        sessionTest {
            for (dark in listOf(true, false)) {
                val world = RoamWorld(this, stun = silentStun)
                if (dark) {
                    world.isDark = true
                    world.begins()
                    delay(100)
                } else {
                    world.connected()
                }
                val at = currentTime
                val opened = world.net.everOpened.size
                var most = 0
                repeat(240) {
                    world.phone.addresses.value = if (it % 2 == 0) listOf(MOBILE, WIFI) else listOf(MOBILE)
                    delay(125)
                    most = maxOf(most, world.phone.ends.size)
                }
                assertTrue(most <= 6, "$most sockets at once")
                assertTrue(world.net.everOpened.size - opened <= 60, "${world.net.everOpened.size - opened} sockets")
                val perGeneration =
                    world.phone.told
                        .groupBy { it.first.generation }
                        .maxOf { it.value.size }
                assertTrue(perGeneration <= 20, "$perGeneration candidates in one generation")
                assertTrue(world.phone.asked.size <= 7, "${world.phone.asked.map { it - at }}")
                if (!dark) world.isWell(at)
            }
        }

    /** The end on the other network stays open. It goes with its network or its connection, and a restart has another in its place. */
    @Test
    fun theOtherNetworkStaysOpen() =
        sessionTest {
            val world = RoamWorld(this)
            world.connected()
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            delay(60_000)
            assertEquals(setOf(MOBILE, WIFI), ipsOf(world.phone.ends))
            assertEquals(2, world.phone.ends.size)
            assertEquals(MOBILE, world.phone.local())
            world.phone.pc.restartIce()
            delay(60_000)
            assertEquals(setOf(MOBILE, WIFI), ipsOf(world.phone.ends))
            assertEquals(2, world.phone.ends.size)
            world.phone.addresses.value = listOf(MOBILE)
            delay(1)
            assertEquals(setOf(MOBILE), ipsOf(world.phone.ends))
            world.nothingLostOrTwice()
        }

    /** The pair is silent and a restart looks for whatever answers: the word of the system, which goes over to a dead network, holds up no other one. */
    @Test
    fun theDefaultNetworkGetsNoHeadStartOnceThePairIsSilent() =
        sessionTest {
            for (after in listOf(1L, 45L, 100L, 140L)) {
                val world = RoamWorld(this)
                world.phone.addresses.value = listOf(MOBILE, WIFI, WIFI_2)
                world.connected()
                world.dies(MOBILE)
                world.dies(WIFI)
                while (world.phone.asked.isEmpty()) delay(1)
                val asked = currentTime
                delay(after)
                world.phone.defaultIs("wifi", WIFI)
                world.phone.pc.connectionState
                    .first { it is PeerConnectionState.Connected && world.phone.local() == WIFI_2 }
                assertTrue(currentTime - asked <= 600, "$after: after ${currentTime - asked} ms")
                delay(20_000)
                world.nothingLostOrTwice()
            }
        }

    /** The data waits for nothing but the path: neither for a timer that has backed off nor for another one, and it goes on evenly after that. */
    private fun afterAnOutageOf(dark: Long) {
        run {
            for (to in listOf(listOf(MOBILE), listOf(WIFI), listOf(WIFI, WIFI_2))) {
                sessionTest {
                    val world = RoamWorld(this)
                    if (to.size == 2) world.peer.addresses.value = listOf(BOB, "10.0.0.22")
                    world.connected()
                    world.isDark = true
                    world.phone.addresses.value = emptyList()
                    delay(dark)
                    world.isDark = false
                    if (MOBILE !in to) world.dies(MOBILE)
                    val back = currentTime
                    world.phone.addresses.value = to
                    delay(30_000)
                    for (h in listOf(world.phone, world.peer)) {
                        val gaps = (listOf(back) + h.got.map { it.second }.filter { it > back }).zipWithNext { a, b -> b - a }
                        // Before its timer of one second has run out nothing is taken for lost.
                        val soon = maxOf(500, 1_300 - dark)
                        assertTrue(gaps.first() <= soon, "$dark to $to: after ${gaps.first()} ms")
                        assertTrue(gaps.drop(1).all { it <= 300 }, "$dark to $to: ${gaps.filter { it > 300 }}")
                    }
                    world.nothingLostOrTwice()
                }
            }
        }
    }

    @Test
    fun afterAnOutageOf700MsTheDataFlowsWithThePath() = afterAnOutageOf(700L)

    @Test
    fun afterAnOutageOf2SecondsTheDataFlowsWithThePath() = afterAnOutageOf(2_000L)

    @Test
    fun afterAnOutageOf12SecondsTheDataFlowsWithThePath() = afterAnOutageOf(12_000L)

    @Test
    fun afterAnOutageOfAMinuteTheDataFlowsWithThePath() = afterAnOutageOf(60_000L)

    // ------------------------------------------------------------------------------------------------ every order

    private enum class Act {
        /** Another network is there, and it works. */
        Comes,

        /** The network the phone was on is gone, and nobody answers there any more. */
        Goes,

        /** Every network has another address. */
        AddressChanges,

        /** What both sides have signalled and what they signal arrives; before the first of these it waits. */
        AnswerArrives,

        /** Checks get through, so a pair is nominated; before the first of these nothing does. */
        Nomination,
        Close,
    }

    private suspend fun TestScope.follow(
        fromConnected: Boolean,
        acts: List<Act>,
    ) {
        val world = RoamWorld(this, stun = silentStun)
        if (fromConnected) world.connected(quietly = true) else world.begins()
        delay(1)
        if (!fromConnected) world.peer.talk(world.phone)
        world.signalsPass.value = false
        world.isDark = !fromConnected
        val here = ArrayDeque(listOf(MOBILE))
        var next = 20
        for (act in acts) {
            when (act) {
                Act.Comes -> here += "10.0.1.${next++}"
                Act.Goes -> here.removeFirstOrNull()?.let { world.dies(it) }
                Act.AddressChanges -> {
                    val names = here.map { "10.0.1.${next++}" }
                    for (ip in here) world.dies(ip)
                    here.clear()
                    here += names
                }
                Act.AnswerArrives -> world.signalsPass.value = true
                Act.Nomination -> world.isDark = false
                Act.Close -> {
                    world.phone.pc.close()
                    world.phone.addresses.value = listOf("10.0.1.${next++}") // nobody listens any more
                    delay(1)
                    assertEquals(emptyList(), world.phone.ends)
                    return
                }
            }
            world.phone.addresses.value = here.toList()
            delay(100)
            assertTrue(world.phone.ends.size <= 3 * (here.size + 1), "$act: ${world.phone.ends}")
        }
        world.signalsPass.value = true
        world.isDark = false
        if (here.isEmpty()) {
            here += "10.0.1.${next++}"
            world.phone.addresses.value = here.toList()
        }
        val allIsWell = currentTime
        while (!world.phone.hasSettledOn(here)) {
            assertTrue(currentTime - allIsWell < 45_000, "${world.phone.pc.connectionState.value} on ${world.phone.ends} of $here")
            delay(250)
        }
        val since = currentTime
        delay(2_000)
        for (h in listOf(world.phone, world.peer)) {
            assertTrue(h.longestSilence(since) <= 300, "silent for ${h.longestSilence(since)} ms")
            h.nothingAfterTheEnd()
        }
        world.nothingLostOrTwice()
        world.phone.pc.close()
        world.peer.pc.close()
        assertEquals(emptySet(), world.net.openEnds)
    }

    /** It is connected on one of [here], has given the ends back that neither carry nor are kept ready, and wants nothing. */
    private fun RoamHost.hasSettledOn(here: Collection<String>): Boolean =
        pc.connectionState.value is PeerConnectionState.Connected &&
            local() in here &&
            ends.size == minOf(2, here.size) &&
            pc.negotiationNeeded.value == NegotiationNeed.NotNeeded

    /** What is done once says it all the second time ([Act.AnswerArrives], [Act.Nomination]), and nothing comes after the close. */
    private fun orders(
        length: Int,
        of: List<Act>,
    ): List<List<Act>> =
        if (length == 0) {
            listOf(emptyList())
        } else {
            orders(length - 1, of).flatMap { so ->
                if (so.lastOrNull() == Act.Close) return@flatMap listOf(so)
                of.filter { it !in so || (it != Act.AnswerArrives && it != Act.Nomination) }.map { so + it }
            }
        }

    private fun everyOrder(
        fromConnected: Boolean,
        part: Int,
    ) {
        // A connection has its pair already.
        for ((i, acts) in orders(STEPS, if (fromConnected) Act.entries - Act.Nomination else Act.entries).withIndex()) {
            if (i % EVERY_ORDER_PARTS != part) continue
            sessionTest {
                try {
                    follow(fromConnected, acts)
                } catch (e: Throwable) {
                    throw AssertionError("$acts: ${e.message}", e)
                }
            }
        }
    }

    // In three parts each: all of the orders together are more than a browser's thread or a slow runner is to be asked for in one test.
    @Test
    fun everyOrderFromTheBeginning0() = everyOrder(fromConnected = false, part = 0)

    @Test
    fun everyOrderFromTheBeginning1() = everyOrder(fromConnected = false, part = 1)

    @Test
    fun everyOrderFromTheBeginning2() = everyOrder(fromConnected = false, part = 2)

    @Test
    fun everyOrderFromAConnection0() = everyOrder(fromConnected = true, part = 0)

    @Test
    fun everyOrderFromAConnection1() = everyOrder(fromConnected = true, part = 1)

    @Test
    fun everyOrderFromAConnection2() = everyOrder(fromConnected = true, part = 2)

    private fun ipsOf(ends: List<com.ditchoom.webrtc.stun.TransportAddress>) = ends.mapTo(HashSet()) { it.ip.toString() }

    private companion object {
        const val WIFI_2 = "10.0.1.10"
        const val STEPS = 3
        const val EVERY_ORDER_PARTS = 3
    }
}

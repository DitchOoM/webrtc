@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.datagramsim.run
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.TurnState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The whole stack on the net, with the named datagram positions lost one at a time; the every-position sweep is the JVM's (WholeStackEveryPositionTest). */
class WholeStackOverVirtualNetTest : WholeStackScenarios() {
    private val named = listOf(0, 1, 2, 3, 5, 8, 13, 21, 34, 55, 89, 144, 233, 377, 610)

    /** The named positions in two tests each, the even and the odd ones of the list: a run of all of them is long on a slow runner and on a browser's thread. */
    private fun namedOf(part: Int): (Int) -> List<Int> = { total -> named.filterIndexed { i, at -> i % 2 == part && at < total } }

    @Test
    fun aDataChannelOverTwoUnreliableNetworksDeliversEveryMessageOnceAndInOrder() {
        if (!canRunDtls()) return
        val w = World()
        w.openChannel()
        w.send(w.alice, 0 until 20)
        w.send(w.bob, 1000 until 1010)
        assertTrue(w.run(240_000) { w.bob.received.size == 20 && w.alice.received.size == 10 }, w.describe())
        assertEquals((0 until 20).toList(), w.bob.received)
        assertEquals((1000 until 1010).toList(), w.alice.received)
        assertTrue(!w.alice.aborted && !w.bob.aborted)
    }

    @Test
    fun theSelectedPairDiesInTheMiddleOfTheRunAndAnIceRestartMovesEveryMessageToAnotherPairWithoutLossOrRepeat() {
        if (!canRunDtls()) return
        restartAfterTheSelectedPairDies(-1)
    }

    @Test
    fun aPairWhereOnlyTheRelayWorksNominatesTheRelayedCandidateAndCarriesTheDataChannel() {
        if (!canRunDtls()) return
        val w = World(relay = true)
        w.cutDirect()
        w.signalWithRelay()
        w.openChannel()
        assertTrue(w.alice.selected!!.local is IceCandidate.Relayed, "alice sends from ${w.alice.selected}")
        w.send(w.alice, 0 until 20)
        w.send(w.bob, 1000 until 1010)
        assertTrue(w.run(240_000) { w.bob.received.size == 20 && w.alice.received.size == 10 }, w.describe())
        assertEquals((0 until 20).toList(), w.bob.received)
        assertEquals((1000 until 1010).toList(), w.alice.received)
        assertTrue(
            w.server!!.relayedToPeers > 0 && w.server.dataIndicationsOut + w.server.channelDataOut > 0,
            "the bytes went through the server",
        )
        assertTrue(!w.alice.aborted && !w.bob.aborted)
    }

    @Test
    fun theDirectPairDiesInTheMiddleOfATransferAndIceRestartsOntoTheRelayWithoutLossOrRepeat() {
        if (!canRunDtls()) return
        switchToTheRelayWhenTheDirectPairDies(-1)
    }

    @Test
    fun theServerRefusesTheRefreshOfTheRelayCarryingTheDataAndTheApplicationGathersAgainAndRestartsWithoutLossOrRepeat() {
        if (!canRunDtls()) return
        val w = World(relay = true, turnLifetime = 20.seconds)
        w.cutDirect()
        w.signalWithRelay()
        w.openChannel()
        val oldRelay = (w.alice.turn!!.state as TurnState.Allocated).relayed
        w.send(w.alice, 0 until 40)
        w.send(w.bob, 1000 until 1020)
        assertTrue(w.run(240_000) { w.bob.received.size >= 8 }, w.describe())
        assertTrue(w.bob.received.size < 40, "the loss has to land with data in flight: ${w.describe()}")

        w.server!!.forgetAllocations()
        assertTrue(w.run(120_000) { w.alice.lostEnds.isNotEmpty() }, w.describe())
        assertEquals(listOf(oldRelay), w.alice.lostEnds, "ICE tells the application which end went")
        assertEquals(1, w.server.allocationsMade, "TURN allocated nothing on its own")

        // The application decides: gather again and restart.
        w.alice.turn.allocate()
        assertTrue(w.run(120_000) { w.alice.turn.state is TurnState.Allocated }, "turn ${w.alice.turn.state}")
        assertNotEquals(oldRelay, (w.alice.turn.state as TurnState.Allocated).relayed)
        w.alice.ice.restart(w.net.now)
        w.bob.ice.restart(w.net.now)
        w.run(1) { false }
        w.exchange()
        for (a in w.alice.addresses) w.alice.ice.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.bob.ice.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.alice.ice.addRemoteCandidate(IceCandidate.host(a))
        for (a in w.alice.addresses) w.bob.ice.addRemoteCandidate(IceCandidate.host(a))
        w.addRelay()

        assertTrue(w.run(600_000) { w.bob.received.size == 40 && w.alice.received.size == 20 }, w.describe())
        assertEquals((0 until 40).toList(), w.bob.received, "once and in order")
        assertEquals((1000 until 1020).toList(), w.alice.received)
        assertTrue(!w.alice.aborted && !w.bob.aborted)
        assertEquals(2, w.server.allocationsMade)
    }

    @Test
    fun theDirectPathCarriesTheDataChannelAtTheNamedPositionsPart0() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::directPath, namedOf(0)))
    }

    @Test
    fun theDirectPathCarriesTheDataChannelAtTheNamedPositionsPart1() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::directPath, namedOf(1)))
    }

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelAtTheNamedPositionsPart0() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::relayOnlyPath, namedOf(0)))
    }

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelAtTheNamedPositionsPart1() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::relayOnlyPath, namedOf(1)))
    }

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageAtTheNamedPositionsPart0() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::restartAfterTheSelectedPairDies, namedOf(0)))
    }

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageAtTheNamedPositionsPart1() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::restartAfterTheSelectedPairDies, namedOf(1)))
    }

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingAtTheNamedPositionsPart0() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::switchToTheRelayWhenTheDirectPairDies, namedOf(0)))
    }

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingAtTheNamedPositionsPart1() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::switchToTheRelayWhenTheDirectPairDies, namedOf(1)))
    }
}

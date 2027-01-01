@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Every position of the run, one datagram lost at a time: about a minute on the JVM, so it is the JVM's alone. Each run is four tests, of the positions
 * 0, 4, 8, ... and 1, 5, 9, ... and so on, so that none of them is a long time in one piece on a slow runner.
 */
class WholeStackEveryPositionTest : WholeStackScenarios() {
    private fun everyFourthFrom(
        part: Int,
        scenario: (Int) -> Int,
    ) {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(scenario) { total -> (0 until total).filter { it % PARTS == part } })
    }

    @Test
    fun theDirectPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart0() = everyFourthFrom(0, ::directPath)

    @Test
    fun theDirectPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart1() = everyFourthFrom(1, ::directPath)

    @Test
    fun theDirectPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart2() = everyFourthFrom(2, ::directPath)

    @Test
    fun theDirectPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart3() = everyFourthFrom(3, ::directPath)

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart0() = everyFourthFrom(0, ::relayOnlyPath)

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart1() = everyFourthFrom(1, ::relayOnlyPath)

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart2() = everyFourthFrom(2, ::relayOnlyPath)

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelWhicheverOneDatagramIsLostPart3() = everyFourthFrom(3, ::relayOnlyPath)

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageWhicheverOneDatagramIsLostPart0() =
        everyFourthFrom(0, ::restartAfterTheSelectedPairDies)

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageWhicheverOneDatagramIsLostPart1() =
        everyFourthFrom(1, ::restartAfterTheSelectedPairDies)

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageWhicheverOneDatagramIsLostPart2() =
        everyFourthFrom(2, ::restartAfterTheSelectedPairDies)

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageWhicheverOneDatagramIsLostPart3() =
        everyFourthFrom(3, ::restartAfterTheSelectedPairDies)

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingWhicheverOneDatagramIsLostPart0() =
        everyFourthFrom(0, ::switchToTheRelayWhenTheDirectPairDies)

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingWhicheverOneDatagramIsLostPart1() =
        everyFourthFrom(1, ::switchToTheRelayWhenTheDirectPairDies)

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingWhicheverOneDatagramIsLostPart2() =
        everyFourthFrom(2, ::switchToTheRelayWhenTheDirectPairDies)

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingWhicheverOneDatagramIsLostPart3() =
        everyFourthFrom(3, ::switchToTheRelayWhenTheDirectPairDies)

    private companion object {
        const val PARTS = 4
    }
}

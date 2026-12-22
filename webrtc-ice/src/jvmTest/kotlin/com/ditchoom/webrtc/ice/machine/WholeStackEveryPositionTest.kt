@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every position of the run, one datagram lost at a time: about a minute on the JVM, so it is the JVM's alone. */
class WholeStackEveryPositionTest : WholeStackScenarios() {
    @Test
    fun theDirectPathCarriesTheDataChannelWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::directPath))
    }

    @Test
    fun aRelayOnlyPathCarriesTheDataChannelWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::relayOnlyPath))
    }

    @Test
    fun anIceRestartAfterTheSelectedPairDiesMovesEveryMessageWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::restartAfterTheSelectedPairDies))
    }

    @Test
    fun theSwitchToTheRelayWhenTheDirectPairDiesLosesNothingWhicheverOneDatagramIsLost() {
        if (!canRunDtls()) return
        assertEquals(emptyList(), lostAtPositions(::switchToTheRelayWhenTheDirectPairDies))
    }
}

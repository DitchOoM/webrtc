@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IcePath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The ICE generation of an RFC 8445 section 9 restart on the machine: continuity, rollback, consent and roles. Each claim used to be
 * absent or true by accident: continuity worked only because a selected-pair field was never cleared, a rollback left the agent
 * advertising credentials no peer had seen, and the peer's consent checks went unanswered for the whole restart window.
 * (Retiring the outgoing generation's ends once the new pair nominates is IceGathererTest.aRestartKeepsTheOutgoingEnds...)
 */
class IceRestartGenerationOverVirtualNetTest : IceWorlds() {
    private fun connected(): World {
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)))
        assertTrue(w.run { w.bothConnected() && w.alice.selected != null && w.bob.selected != null }, "connected: ${w.alice.machine.state}")
        w.runFor(10)
        return w
    }

    private fun World.throughConsent() = runFor((IceConfig().consentTimeout + IceConfig().consentInterval).inWholeMilliseconds)

    private fun World.bobGets(byte: Byte): Boolean {
        val before = bob.upper.received.size
        alice.upper.send(byteArrayOf(0x16, byte))
        return run { bob.upper.received.size > before }
    }

    @Test
    fun dataKeepsFlowingOnTheRetainedPairWhileTheRestartIsInFlight() {
        val w = connected()
        val before = w.alice.selected!!
        w.alice.machine.restart(w.net.now)
        w.runFor(1)
        val restarting = assertIs<IcePath.Restarting>(w.alice.machine.path, "the restart window is a named state")
        assertEquals(before, restarting.previous, "application data continues on the pair the old generation nominated")
        assertTrue(w.bobGets(1), "and it is carried: the peer receives what is sent during the restart window")
    }

    @Test
    fun aRestartRegeneratesTheCredentialsAndReturnsTheOnesTheAgentNowHonours() {
        val w = connected()
        val before = w.alice.machine.localCredentials
        val applied = w.alice.machine.restart(w.net.now)
        assertNotEquals(before.ufrag, applied.ufrag, "a restart regenerates the ufrag (RFC 8445 section 9)")
        assertNotEquals(before.password, applied.password, "and the password")
        assertEquals(applied, w.alice.machine.localCredentials, "an offer built from the returned credentials cannot be stale")
    }

    @Test
    fun aRolledBackRestartRestoresThePreviousGenerationAndItStaysLive() {
        val w = connected()
        val before = w.alice.machine.localCredentials
        val pairBefore = w.alice.selected!!
        val restarted = w.alice.machine.restart(w.net.now)
        assertNotEquals(before, restarted, "the restart generation is live")
        w.runFor(1)
        w.alice.machine.rollbackRestart(w.net.now)
        w.runFor(1)
        assertEquals(before, w.alice.machine.localCredentials, "rollback restores credentials the peer has actually seen")
        assertEquals(IcePath.Nominated(pairBefore), w.alice.machine.path, "the pair is nominated again, not merely retained")
        assertEquals(IceConnectionState.Completed(pairBefore), w.alice.machine.state)
        assertTrue(w.bobGets(2), "the restored generation still carries data")
        w.throughConsent()
        assertEquals(IceConnectionState.Completed(pairBefore), w.alice.machine.state, "consent keeps refreshing after a rollback")
    }

    @Test
    fun theRetainedGenerationAnswersThePeersConsentChecksForTheWholeRestartWindow() {
        // Only alice restarts. Bob still holds alice's old credentials and keeps refreshing consent (RFC 7675) on the pair alice is
        // deliberately still carrying data over. Ignored, bob would revoke consent and tear down the session RFC 8445 section 9 keeps.
        val w = connected()
        w.alice.machine.restart(w.net.now)
        w.throughConsent()
        assertIs<IcePath.Restarting>(w.alice.machine.path, "alice is still mid-restart")
        assertIs<IceConnectionState.Completed>(w.bob.machine.state, "bob's consent survived the whole restart window")
    }

    @Test
    fun aRestartDoesNotRedetermineTheRoles() {
        // RFC 8445 section 9 and 6.1.1: agents must not redetermine the roles as part of an ICE restart.
        val w = connected()
        val aliceRole = w.alice.agent.role
        val bobRole = w.bob.agent.role
        assertNotEquals(aliceRole, bobRole, "the roles before the restart are opposite")
        w.alice.machine.restart(w.net.now)
        w.bob.machine.restart(w.net.now)
        w.runFor(1)
        w.alice.machine.setRemoteCredentials(w.bob.machine.localCredentials)
        w.bob.machine.setRemoteCredentials(w.alice.machine.localCredentials)
        for (a in w.alice.addresses) w.alice.machine.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.bob.machine.addLocalCandidate(IceCandidate.host(a))
        for (a in w.bob.addresses) w.alice.machine.addRemoteCandidate(IceCandidate.host(a))
        for (a in w.alice.addresses) w.bob.machine.addRemoteCandidate(IceCandidate.host(a))
        assertTrue(w.run { w.bothConnected() && w.alice.machine.path is IcePath.Nominated && w.bob.machine.path is IcePath.Nominated })
        assertEquals(aliceRole, w.alice.agent.role, "alice keeps her role across the restart")
        assertEquals(bobRole, w.bob.agent.role, "bob keeps his")
    }

    @Test
    fun aRestartOnTopOfAnInFlightRestartKeepsTheOriginalRetainedPair() {
        // The second restart's generation never nominated, so it owns nothing to preserve; letting it become the retained one would
        // drop the live pair and the data riding it.
        val w = connected()
        val original = w.alice.selected!!
        w.alice.machine.restart(w.net.now)
        w.runFor(1)
        w.alice.machine.restart(w.net.now)
        w.runFor(1)
        assertEquals(original, assertIs<IcePath.Restarting>(w.alice.machine.path).previous)
        assertTrue(w.bobGets(3))
    }
}

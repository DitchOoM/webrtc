@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.datagramsim.MS
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Consent freshness (RFC 7675) on the machine, with a peer that goes deaf, slow or well again at times the test names.
 *
 * Revocation is terminal (RFC 7675 section 5.1: after consent is lost the same credentials must not be used on the affected 5-tuple
 * again, a new session or an ICE restart is needed): a resurrection erases its own evidence, because the path would run
 * Nominated, Unnominated, Nominated and a test that reads the pair afterwards sees a healthy agent. So these tests assert the
 * absence of a later transition, over a window in which the peer keeps probing.
 *
 * Alice is the agent under test. Bob either keeps probing her (consent every 5 s, a timeout of ten minutes, so he outlives her) or is
 * silent (consent an hour apart), which leaves her own consent checks as the only datagrams she sends while she is deaf-fed.
 */
class IceConsentOverVirtualNetTest : IceWorlds() {
    private val rfcDefaults = IceConfig(bufferFactory = factory)
    private val probing = IceConfig(bufferFactory = factory, consentInterval = 5.seconds, consentTimeout = 10.minutes)
    private val silent = IceConfig(bufferFactory = factory, consentInterval = 1.hours, consentTimeout = 3.hours)

    private class Sent(
        val at: Long,
        val index: Int,
    )

    private inner class Scene(
        val w: World,
    ) {
        /** Alice to bob datagrams, with the virtual time they were sent at. */
        val aliceSent = ArrayList<Sent>()
        val bobSent = ArrayList<Sent>()
        var aliceHears = true
        var bobHears = true
        private val a =
            w.alice.addresses
                .single()
                .toPeerKey()
        private val b =
            w.bob.addresses
                .single()
                .toPeerKey()

        init {
            w.net.dropRule =
                VirtualDatagramNet.DropRule { from: PeerKey, to: PeerKey, index ->
                    val now = w.net.now.raw
                    when {
                        from == a && to == b -> {
                            aliceSent += Sent(now, index)
                            !bobHears
                        }
                        from == b && to == a -> {
                            bobSent += Sent(now, index)
                            !aliceHears
                        }
                        else -> false
                    }
                }
        }

        fun connect() {
            assertTrue(w.run { w.bothConnected() }, "connected: ${w.alice.machine.state} ${w.bob.machine.state}")
            w.runFor(100)
        }

        fun runForSeconds(s: Long) = w.runFor(s * 1_000)

        fun aliceState() = w.alice.machine.state
    }

    private fun scene(
        alice: IceConfig = rfcDefaults,
        bob: IceConfig = silent,
        latencyMillis: Long = 0,
    ): Scene {
        val net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)
        val a = v4(0, 1, 4000)
        val b = v4(0, 2, 5000)
        val pa = peer(net, IceRole.Controlling, 1, listOf(a), upperA, upperB, alice)
        val pb = peer(net, IceRole.Controlled, 2, listOf(b), upperB, upperA, bob)
        pa.machine.setRemoteCredentials(pb.machine.localCredentials)
        pb.machine.setRemoteCredentials(pa.machine.localCredentials)
        pa.machine.addRemoteCandidate(IceCandidate.host(b))
        pb.machine.addRemoteCandidate(IceCandidate.host(a))
        return Scene(World(net, pa, pb))
    }

    private fun Scene.waitForFailure() {
        assertTrue(w.run(limit = 120_000) { aliceState() is IceConnectionState.Failed }, "consent expired: ${aliceState()}")
        assertEquals(IceConnectionState.Failed(IceFailureReason.ConsentExpired), aliceState(), "with the typed reason")
    }

    @Test
    fun anInboundCheckCannotReviveAPairWhoseConsentExpired() {
        val s = scene(bob = probing)
        s.connect()
        s.bobHears = false // bob goes deaf to alice's consent checks but keeps probing her
        s.waitForFailure()
        val probesBefore = s.bobSent.size
        s.runForSeconds(120)
        assertTrue(s.bobSent.size > probesBefore + 5, "the peer really kept probing: ${s.bobSent.size - probesBefore}")
        assertIs<IceConnectionState.Failed>(s.aliceState(), "an inbound check must not re-nominate a revoked pair")
        assertEquals(IcePath.Unnominated, s.w.alice.machine.path, "and application data has nowhere to go")
    }

    @Test
    fun aRevokedGenerationTransmitsNothingMoreAndAnswersNoCheck() {
        val s = scene(bob = probing)
        s.connect()
        s.bobHears = false
        s.waitForFailure()
        val sentBefore = s.aliceSent.size
        s.runForSeconds(120)
        assertEquals(
            sentBefore,
            s.aliceSent.size,
            "RFC 7675 section 5.1: no datagram leaves on the revoked 5-tuple, not even an answer to a probe",
        )
    }

    @Test
    fun aCandidateTrickledInAfterRevocationStartsNoCheckAndArmsNoClock() {
        val s = scene(bob = silent)
        s.connect()
        s.bobHears = false
        s.waitForFailure()
        val sentBefore = s.aliceSent.size
        s.w.alice.machine
            .addRemoteCandidate(IceCandidate.host(v4(0, 3, 6000)))
        s.w.alice.machine
            .addRemoteCandidate(IceCandidate.host(v4(0, 4, 6000)))
        s.runForSeconds(120)
        assertEquals(sentBefore, s.aliceSent.size, "a late candidate pairs on a finished generation and changes nothing")
        assertIs<IceConnectionState.Failed>(s.aliceState())
    }

    @Test
    fun anIceRestartIsTheRecoveryFromARevokedGeneration() {
        val s = scene(bob = probing)
        s.connect()
        s.bobHears = false
        s.waitForFailure()
        val before = s.w.alice.machine.localCredentials
        s.bobHears = true // the peer answers again, on new credentials, as a real one would after renegotiation
        s.w.alice.machine
            .restart(s.w.net.now)
        s.w.bob.machine
            .restart(s.w.net.now)
        s.runForSeconds(1)
        assertNotEquals(before, s.w.alice.machine.localCredentials)
        s.w.alice.machine
            .setRemoteCredentials(s.w.bob.machine.localCredentials)
        s.w.bob.machine
            .setRemoteCredentials(s.w.alice.machine.localCredentials)
        for (a in s.w.alice.addresses) {
            s.w.alice.machine
                .addLocalCandidate(IceCandidate.host(a))
        }
        for (b in s.w.bob.addresses) {
            s.w.bob.machine
                .addLocalCandidate(IceCandidate.host(b))
        }
        for (b in s.w.bob.addresses) {
            s.w.alice.machine
                .addRemoteCandidate(IceCandidate.host(b))
        }
        for (a in s.w.alice.addresses) {
            s.w.bob.machine
                .addRemoteCandidate(IceCandidate.host(a))
        }
        assertTrue(
            s.w.run {
                s.w.bothConnected() && s.w.alice.machine.path is IcePath.Nominated
            },
            "the restart revives the session: ${s.aliceState()}",
        )
    }

    @Test
    fun consentChecksArePacedIndependentlyAndJitteredNotRetransmittedIntoABackoffChain() {
        // RFC 7675 section 4.1: each check is a fresh Binding request, transmitted once, and each interval is randomized between 0.8
        // and 1.2 times the basic period. Run as retransmitting transactions they front-load (0, 0.5, 1.5, 3.5, 7.5, 15.5 s) and leave
        // a 16 s hole inside the 30 s window they defend. The observable that separates the two shapes is the gap, not the count.
        val s = scene()
        s.connect()
        val from = s.aliceSent.size
        s.bobHears = false
        s.waitForFailure()
        val times = s.aliceSent.drop(from).map { it.at }
        assertTrue(times.size >= 5, "the revocation window gets about six chances: ${times.size}")
        val gaps = times.zipWithNext { a, b -> (b - a) / MS }
        val interval = rfcDefaults.consentInterval.inWholeMilliseconds
        assertTrue(gaps.max() <= interval * 6 / 5, "no gap above 1.2 times the interval: $gaps")
        assertTrue(gaps.min() >= interval * 4 / 5, "none below 0.8 times: $gaps")
        assertTrue(gaps.toSet().size > 1, "the intervals are randomized, not a fixed cadence: $gaps")
    }

    /** When the host has somewhere else to go, a check without an answer is followed by others at once: for three seconds, and then no more. */
    @Test
    fun withAnotherAddressAnUnansweredCheckIsLookedIntoForThreeSeconds() {
        val s = scene()
        s.connect()
        s.w.alice.machine
            .setUsable(listOf(LocalInterface(NetworkId("other"), v4(0, 9, 0))))
        s.runForSeconds(20)
        val from = s.aliceSent.size
        s.bobHears = false
        s.waitForFailure()
        val gaps = s.aliceSent.drop(from).zipWithNext { a, b -> (b.at - a.at) / MS }
        assertEquals(listOf(1_000L, 500L, 500L, 500L, 500L), gaps.take(5), "$gaps")
        assertTrue(gaps.drop(5).all { it >= 4_000 }, "$gaps")
    }

    /** A slow answer is an answer. */
    @Test
    fun withAnotherAddressASlowPathIsNotAskedMoreOften() {
        val s = scene(latencyMillis = 400)
        s.connect()
        s.w.alice.machine
            .setUsable(listOf(LocalInterface(NetworkId("other"), v4(0, 9, 0))))
        s.runForSeconds(10)
        val from = s.aliceSent.size
        s.runForSeconds(60)
        val gaps = s.aliceSent.drop(from).zipWithNext { a, b -> (b.at - a.at) / MS }
        assertTrue(gaps.size >= 9 && gaps.all { it >= 4_000 }, "$gaps")
    }

    @Test
    fun consentSurvivesAPathWhoseRoundTripExceedsTheCheckInterval() {
        // A double-hopped relay, a satellite leg: the round trip is several intervals, so every response arrives after the next check is
        // already out. Matching only the newest id would never refresh consent and would revoke a working link; the outstanding ids are a
        // set, bounded by the revocation window.
        val s = scene(latencyMillis = 6_000)
        s.connect()
        s.runForSeconds(5 * 60)
        assertIs<IceConnectionState.Completed>(s.aliceState(), "five minutes, ten revocation windows, and the pair is alive")
    }

    @Test
    fun consentRecoversWhenThePathHealsInsideTheRevocationWindow() {
        // The peer goes deaf and heals with a third of the window to run. Paced probes arrive at about 5 s spacing, so one lands on the
        // healed path. A retransmit chain had nothing in flight across the healed stretch and revoked a recovered path.
        val s = scene()
        s.connect()
        s.bobHears = false
        s.runForSeconds(20)
        s.bobHears = true
        s.runForSeconds(120)
        assertIs<IceConnectionState.Completed>(s.aliceState(), "a path that heals inside the revocation window keeps its consent")
    }
}

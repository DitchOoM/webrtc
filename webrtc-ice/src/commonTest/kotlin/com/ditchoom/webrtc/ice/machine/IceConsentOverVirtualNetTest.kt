@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.datagramsim.MS
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.RoundTrip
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

    /** When the host has somewhere else to go, what is silent is asked by one more check, of four datagrams, and then by no other. */
    @Test
    fun aPairThatIsSilentIsAskedFourTimesMoreAndNotAgain() {
        val s = scene()
        s.connect()
        s.w.alice.machine
            .setUsable(listOf(LocalInterface(NetworkId("other"), v4(0, 9, 0))))
        repeat(3) { silence ->
            s.bobHears = true
            s.runForSeconds(20)
            val from = s.aliceSent.size
            s.bobHears = false
            // Every reason there is asks for the same check.
            repeat(200) {
                s.w.alice.machine
                    .hintNetworkChanged()
                s.w.net.advanceTo(Nanos(s.w.net.now.raw + 100 * MS))
                s.w.alice.host
                    .turn(s.w.net.now)
            }
            val times = s.aliceSent.drop(from).map { it.at / MS }
            val asked = listOf(0L, 500L, 1_500L, 3_500L).map { it + times.first() }
            assertTrue(times.containsAll(asked), "silence $silence: $times")
            val forConsent = (times - asked.toSet()).zipWithNext { a, b -> b - a }
            assertTrue(forConsent.size in 2..4 && forConsent.all { it in 4_000..6_100 }, "silence $silence: $times")
        }
    }

    /** An answered check is over: nothing of it goes out again, and the next reason has one of its own. */
    @Test
    fun aHintIsOneCheckWhenItIsAnswered() {
        val s = scene(latencyMillis = 20)
        s.connect()
        s.w.runFor(500) // the first check for consent is at least four seconds away
        val from = s.aliceSent.size
        repeat(3) {
            s.w.alice.machine
                .hintNetworkChanged()
            s.w.alice.host
                .turn(s.w.net.now)
            s.w.runFor(1_000)
            assertEquals(it + 1, s.aliceSent.size - from)
        }
    }

    /** The answer to a check that went out twice may be to the first or to the second, so it says nothing about the round trip. */
    @Test
    fun aCheckThatWentOutTwiceMeasuresNoRoundTrip() {
        val s = scene(latencyMillis = 20)
        s.connect()
        s.w.runFor(500)
        val before = s.w.alice.agent.roundTrip
        assertIs<RoundTrip.Measured>(before)
        s.bobHears = false
        s.w.alice.machine
            .hintNetworkChanged()
        s.w.alice.host
            .turn(s.w.net.now)
        s.bobHears = true
        s.w.runFor(1_000)
        assertEquals(before.time, assertIs<RoundTrip.Measured>(s.w.alice.agent.roundTrip).time)
    }

    /**
     * The system stops the process for a while, or the device sleeps, with a check on its way whose answer is lost. The first thing seen afterwards
     * is a long time in which nobody listened. That is no silence of the peer's: what waits in the socket is read, and the pair is asked.
     */
    @Test
    fun aTimeInWhichNobodyListenedIsNoSilence() {
        for (stopped in listOf(4_000L, 8_000L, 20_000L)) {
            for (answerIsLost in listOf(true, false)) {
                for (goodAfterwards in listOf(true, false)) {
                    val s = scene(latencyMillis = 20)
                    s.connect()
                    s.w.alice.machine
                        .setUsable(listOf(LocalInterface(NetworkId("other"), v4(0, 9, 0))))
                    s.runForSeconds(7)
                    // Up to the next check, and no further.
                    val before = s.aliceSent.size
                    assertTrue(s.w.run { s.aliceSent.size > before })
                    s.aliceHears = !answerIsLost
                    repeat((stopped / 10).toInt()) {
                        s.w.net.advanceTo(Nanos(s.w.net.now.raw + 10 * MS))
                        s.w.bob.host
                            .turn(s.w.net.now)
                    }
                    s.aliceHears = true
                    s.bobHears = goodAfterwards
                    val sent = s.aliceSent.size
                    s.w.runFor(100)
                    val what = "stopped for $stopped ms, answer lost: $answerIsLost"
                    if (answerIsLost) assertTrue(s.aliceSent.size > sent, "$what: it asks at once")
                    s.w.runFor(3_300)
                    assertEquals(0, s.w.alice.stranded(), "$what: too early to say")
                    s.w.runFor(8_000)
                    assertEquals(if (goodAfterwards) 0 else 1, s.w.alice.stranded(), "$what, good afterwards: $goodAfterwards")
                }
            }
        }
    }

    /** When, from now on, the pair in use counts as silent. */
    private fun Scene.strandedAt(): Long {
        assertEquals(0, w.alice.stranded())
        repeat(3_000) {
            w.net.advanceTo(Nanos(w.net.now.raw + 10 * MS))
            for (host in w.hosts) host.turn(w.net.now)
            if (w.alice.stranded() > 0) return w.net.now.raw / MS
        }
        error("it never counts as silent: ${aliceState()}")
    }

    /** The fourth question has half a second for its answer, as the first has. */
    @Test
    fun afterAHintAPairIsSilentHalfASecondAfterTheFourthQuestion() {
        val s = scene()
        s.connect()
        s.w.alice.machine
            .setUsable(listOf(LocalInterface(NetworkId("other"), v4(0, 9, 0))))
        s.runForSeconds(20)
        s.bobHears = false
        val from = s.w.net.now.raw / MS
        s.w.alice.machine
            .hintNetworkChanged()
        s.w.alice.host
            .turn(s.w.net.now)
        assertTrue(s.strandedAt() - from in 4_000..4_010)
    }

    /** Something is heard of a peer that answers nothing. The check that ran meanwhile says nothing about the time after, and there is no other. */
    @Test
    fun afterSomethingWasHeardTwoChecksForConsentDecide() {
        val s = scene()
        s.connect()
        s.w.alice.machine
            .setUsable(listOf(LocalInterface(NetworkId("other"), v4(0, 9, 0))))
        s.runForSeconds(20)
        s.bobHears = false
        s.w.alice.machine
            .hintNetworkChanged()
        s.w.runFor(1_000)
        // It sends four, the last of them 3.5 seconds from here, and hears no answer.
        s.w.bob.machine
            .hintNetworkChanged()
        s.w.runFor(3_600)
        val heard = s.bobSent.last().at / MS
        val silent = s.strandedAt()
        val asked = s.aliceSent.map { it.at / MS }.filter { it > heard } // at that time she answers him
        assertEquals(2, asked.size, "heard at $heard, asked at $asked")
        assertTrue(silent - asked.last() in 500..510, "silent at $silent, asked at $asked")
    }

    /** Nobody gave a hint: the check for consent is the first, and the others follow when its answer is due. */
    @Test
    fun withAnotherAddressAnUnansweredCheckIsLookedInto() {
        val s = scene()
        s.connect()
        s.w.alice.machine
            .setUsable(listOf(LocalInterface(NetworkId("other"), v4(0, 9, 0))))
        s.runForSeconds(20)
        val from = s.aliceSent.size
        s.bobHears = false
        s.waitForFailure()
        val times = s.aliceSent.drop(from).map { it.at / MS }
        val asked = listOf(1_000L, 1_500L, 2_500L, 4_500L).map { it + times.first() }
        assertTrue(times.containsAll(asked), "$times")
        val forConsent = (times - asked.toSet()).zipWithNext { a, b -> b - a }
        assertTrue(forConsent.all { it in 4_000..6_000 }, "$times")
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

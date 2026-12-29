package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.datagramsim.MS
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.network.PathAnswers
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.Silence
import com.ditchoom.webrtc.ice.transactionId
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * What alice asks bob while he is silent, on a virtual clock and with her seeded random source, so every count is exact. Bob asks nothing himself. Her
 * checks for consent and the others look the same on the wire, so [others] tells them apart by their clocks ([apart]).
 */
class SilentPairTest : IceWorlds() {
    private val quiet = IceConfig(bufferFactory = factory, consentInterval = 1.hours, consentTimeout = 3.hours)

    private inner class Scene(
        latencyMillis: Long = 20,
    ) {
        val net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)
        val aliceAt = v4(0, 1, 4000)
        val bobAt = v4(0, 2, 5000)
        val alice = peer(net, IceRole.Controlling, 1, listOf(aliceAt), upperA, upperB)
        val bob = peer(net, IceRole.Controlled, 2, listOf(bobAt), upperB, upperA, quiet)
        val w = World(net, alice, bob)
        val now get() = net.now.raw / MS

        /** When alice sent what, in milliseconds. */
        val sent = ArrayList<Long>()

        /** How often her machine was called. */
        var turns = 0
        var aliceArrives = true
        var bobArrives = true

        init {
            alice.machine.setRemoteCredentials(bob.machine.localCredentials)
            bob.machine.setRemoteCredentials(alice.machine.localCredentials)
            alice.machine.addRemoteCandidate(IceCandidate.host(bobAt))
            bob.machine.addRemoteCandidate(IceCandidate.host(aliceAt))
            net.dropRule =
                VirtualDatagramNet.DropRule { from, _, _ ->
                    if (from == aliceAt.toPeerKey()) {
                        sent += now
                        !aliceArrives
                    } else {
                        !bobArrives
                    }
                }
            assertTrue(w.run { w.bothConnected() })
        }

        /** Runs for [millis], each side when it is its time and when something arrives, as a loop does. */
        fun runFor(millis: Long) {
            val end = net.now.raw + millis * MS
            while (true) {
                val wake = turn().earlier(net.nextDelivery()).fold({ Long.MAX_VALUE }, { it.raw })
                if (wake > end) break
                if (wake > net.now.raw) net.advanceTo(Nanos(wake))
            }
            net.advanceTo(Nanos(end))
        }

        fun turn() =
            alice.host
                .turn(net.now)
                .also { turns++ }
                .earlier(bob.host.turn(net.now))

        /** Until a check has just been answered. The next one for consent is at least four seconds away. */
        fun justAnswered(): Scene {
            val before = sent.size
            assertTrue(w.run { sent.size > before })
            runFor(2 * net.latencyNanos / MS + 1)
            return this
        }

        fun dark(): Scene {
            aliceArrives = false
            bobArrives = false
            return this
        }

        /** What alice sends in [millis] beside her checks for consent, in milliseconds from now. */
        fun others(
            millis: Long,
            fits: (List<Long>) -> Boolean = { true },
            body: () -> Unit = { runFor(millis) },
        ): List<Long> {
            val from = sent.size
            val start = now
            body()
            return apart(sent.drop(from).map { it - start }.filter { it < millis }, fits).others
        }

        /** A datagram that says it comes from bob's address. */
        fun forged(bytes: Int = 20) {
            val payload = factory.allocate(bytes.bytes)
            repeat(bytes) { payload.writeByte(FIRST_OF_DTLS) }
            payload.resetForRead()
            alice.machine.onDatagram(Arrived().apply { relay(Arrived(), bobAt.toPeerKey(), aliceAt.toPeerKey(), payload) }, net.now)
        }

        /** A check that says it comes from bob's address, and whoever made it does not know the password. */
        fun forgedCheck() {
            val key = factory.allocate(8.bytes)
            key.writeText("password")
            key.resetForRead()
            val id = transactionId(Random(sent.size))
            val check = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, id, factory).addMessageIntegrity(key).encode()
            alice.machine.onDatagram(Arrived().apply { relay(Arrived(), bobAt.toPeerKey(), aliceAt.toPeerKey(), check) }, net.now)
        }
    }

    private fun List<Long>.gaps() = zipWithNext { a, b -> b - a }

    /** A word of the system has the pair asked at once and again soon. Where an answer takes nine seconds that is no silence before the first can be there. */
    @Test
    fun onASlowPathAHintMakesNoSilence() {
        val s = Scene(latencyMillis = 4_500).justAnswered()
        s.alice.machine.hintNetworkChanged()
        repeat(200) {
            s.runFor(100)
            assertIs<Silence.None>(s.alice.machine.silence, "after ${it * 100} ms")
        }
        s.dark()
        s.runFor(9_100) // what was on its way has arrived
        s.alice.machine.hintNetworkChanged()
        val isNoticed =
            (1..200).any {
                s.runFor(100)
                s.alice.machine.silence is Silence.Since
            }
        assertTrue(isNoticed, "and when nothing comes any more it is one, before the consent is over")
    }

    /** Without the jitter it were seventeen, and with this random source it is one less. */
    @Test
    fun halfAMinuteOfSilenceIsSixteenQuestions() {
        val s = Scene().justAnswered().dark()
        val asked =
            s.others(29_900, fits = {
                it.take(4) == listOf(0L, 500L, 1_500L, 3_500L) &&
                    it.drop(3).gaps().all { gap ->
                        gap in 1_600..2_400
                    }
            }) {
                s.alice.machine.hintNetworkChanged()
                s.runFor(29_900)
            }
        assertEquals(16, asked.size, "$asked")
    }

    /** Nobody gives a sign: the check for consent is the first question, and the others follow when its answer is due. */
    @Test
    fun aLostCheckForConsentIsFollowedAfterHalfASecond() {
        val s = Scene().justAnswered().dark()
        val from = s.sent.size
        s.runFor(12_000)
        val times = s.sent.drop(from).map { it - s.sent[from] }
        assertEquals(listOf(0L, 500L, 1_000L, 2_000L, 4_000L), times.filter { it in PAUSES })
    }

    /** The bound on everything: a network that comes and goes ten times a second, with every other sign there is. */
    @Test
    fun aFloodOfSignsIsAQuestionEveryHalfSecond() {
        val s = Scene().justAnswered().dark()
        val asked =
            s.others(20_000) {
                repeat(200) {
                    s.alice.machine.hintNetworkChanged()
                    s.alice.machine.hintNetworkBetter()
                    s.alice.machine.applicationSends()
                    s.forged()
                    s.runFor(100)
                }
            }
        assertEquals(40, asked.size, "$asked")
        assertTrue(asked.gaps().all { it >= 500 }, "$asked")
    }

    /** A refusal is told in the turn that asked, and once more in the next. */
    @Test
    fun eightRefusalsInOneInstantAreOneQuestion() {
        val s = Scene().justAnswered().dark()
        val link = s.alice.links.single()
        val from = s.sent.size
        repeat(8) {
            link.refusePeer(s.bobAt.toPeerKey(), DatagramRefusal.PeerRefusal.Unreachable.Host)
            s.turn()
        }
        assertEquals(1, s.sent.size - from)
    }

    /** Each refusal is a reason to ask only if nobody asks yet: they do not shorten a pause. */
    @Test
    fun refusalsInASilenceChangeNothing() {
        val calm = Scene().justAnswered().dark().run { others(25_000) }
        val s = Scene().justAnswered().dark()
        val link = s.alice.links.single()
        val refused =
            s.others(25_000) {
                repeat(250) {
                    if (s.alice.agent.isSilent) link.refusePeer(s.bobAt.toPeerKey(), DatagramRefusal.PeerRefusal.Unreachable.Host)
                    s.runFor(100)
                }
            }
        assertEquals(calm, refused)
    }

    /** A sign comes one second into a pause of two. */
    private fun answersTo(sign: Scene.() -> Unit): List<Long> {
        val s = Scene().justAnswered().dark()
        s.alice.machine.hintNetworkChanged()
        s.runFor(2_500)
        val from = s.sent.size
        val start = s.now
        s.sign()
        s.runFor(1_600)
        return s.sent.drop(from).map { it - start }
    }

    @Test
    fun aSignHasItAskedAtOnceAndTheShortPausesAgain() {
        assertEquals(listOf(1_000L), answersTo { }, "without one")
        assertEquals(listOf(0L, 500L, 1_500L), answersTo { alice.machine.hintNetworkBetter() }, "a better network")
        assertEquals(listOf(0L, 500L, 1_500L), answersTo { alice.machine.hintNetworkChanged() }, "another network")
        assertEquals(listOf(0L, 500L, 1_500L), answersTo { forged() }, "something from the peer's address")
        assertEquals(listOf(0L, 500L, 1_500L), answersTo { alice.machine.applicationSends() }, "the application sends")
        assertEquals(listOf(1_000L), answersTo { forgedCheck() }, "a check with a wrong password")
    }

    /** The system refuses what is sent, and then takes it. */
    @Test
    fun aSendThatWorksAfterARefusalIsASign() {
        val times =
            answersTo {
                alice.links.single().refusePeer(bobAt.toPeerKey(), DatagramRefusal.PeerRefusal.Unreachable.Host)
                turn()
                alice.upper.send(byteArrayOf(FIRST_OF_DTLS, 1))
                turn()
            }
        // The datagram itself, and then the checks.
        assertEquals(listOf(0L, 0L, 500L, 1_500L), times)
    }

    /** What comes from the peer goes on, and nothing of ours arrives. A stream of datagrams is one sign, not one each. */
    @Test
    fun aPathThatWorksOneWayIsAskedOnceMore() {
        val calm = Scene().justAnswered().dark().run { others(24_000) }
        val s = Scene().justAnswered().dark()
        s.bobArrives = true
        val oneWay =
            s.others(24_000) {
                repeat(240) {
                    s.bob.upper.send(byteArrayOf(FIRST_OF_DTLS, 1))
                    s.runFor(100)
                }
            }
        assertTrue(oneWay.size - calm.size in 0..1, "$oneWay, and without: $calm")
        assertTrue(oneWay.gaps().all { it >= 500 }, "$oneWay")
    }

    /** The application sends all the time: one sign as well. */
    @Test
    fun anApplicationThatGoesOnSendingIsOneSign() {
        val calm = Scene().justAnswered().dark().run { others(24_000) }
        val s = Scene().justAnswered().dark()
        val sending =
            s.others(24_000) {
                repeat(240) {
                    s.alice.machine.applicationSends()
                    s.runFor(100)
                }
            }
        assertTrue(sending.size - calm.size in 0..1, "$sending, and without: $calm")
    }

    /**
     * Whoever knows the two addresses can send in bob's name. That it does not verify is not known before an answer comes, so it is a sign, and the most a
     * stranger can make of it is the budget: two checks a second, for as long as the pair has consent. In a pair that answers it gets nothing.
     */
    @Test
    fun aStrangerGetsNoMoreThanTheBudget() {
        for (every in listOf(1L, 100L, 600L, 2_100L)) {
            val s = Scene().justAnswered().dark()
            val asked =
                s.others(24_000) {
                    repeat((24_000 / every).toInt()) {
                        s.forged()
                        s.runFor(every)
                    }
                }
            assertTrue(asked.gaps().all { it >= 500 } && asked.size <= 48, "one every $every ms: $asked")

            val healthy = Scene().justAnswered()
            val before = healthy.sent.size
            repeat((3_000 / every).toInt()) {
                healthy.forged()
                healthy.forgedCheck()
                healthy.runFor(every)
            }
            assertEquals(before, healthy.sent.size, "one every $every ms on a pair that answers")
        }
    }

    @Test
    fun checksWithAWrongPasswordChangeNothing() {
        val calm = Scene().justAnswered().dark().run { others(24_000) }
        val s = Scene().justAnswered().dark()
        val asked =
            s.others(24_000) {
                repeat(240) {
                    s.forgedCheck()
                    s.runFor(100)
                }
            }
        assertEquals(calm, asked)
    }

    /** Signs that come while the pair answers, but the one that says the addresses are others. */
    @Test
    fun onAPairThatAnswersASignIsNoReasonToAsk() {
        val s = Scene().justAnswered()
        val from = s.sent.size
        repeat(30) {
            s.alice.machine.hintNetworkBetter()
            s.alice.machine.applicationSends()
            s.bob.upper.send(byteArrayOf(FIRST_OF_DTLS, 1))
            s.runFor(100)
        }
        assertEquals(from, s.sent.size)
        s.alice.machine.hintNetworkChanged()
        s.runFor(500)
        assertEquals(from + 1, s.sent.size)
    }

    /** The device sleeps in a silence. One check goes out in the first turn, and not one for each clock that has run out. */
    @Test
    fun afterASleepOneCheckGoesOutAtOnce() {
        for (slept in listOf(3_000L, 10_000L, 20_000L)) {
            val s = Scene().justAnswered().dark()
            s.runFor(6_100) // the check for consent is out, and has no answer
            s.net.advanceTo(Nanos(s.net.now.raw + slept * MS))
            val from = s.sent.size
            val start = s.now
            s.runFor(400)
            assertEquals(listOf(0L), s.sent.drop(from).map { it - start }, "after $slept ms")
        }
    }

    /**
     * The host has another address. A restart is asked for when four questions had their time, 4.0 seconds after the first: as before there were more
     * than four, however many signs come, and no sooner either.
     */
    @Test
    fun aRestartIsAskedForWhenItAlwaysWas() {
        for (signsEvery in listOf(Long.MAX_VALUE, 700L, 100L)) {
            val s = Scene().justAnswered().dark()
            s.alice.machine.hintNetworkChanged()
            val start = s.now
            while (s.alice.stranded() == 0) {
                if ((s.now - start) % signsEvery == 0L) s.alice.machine.hintNetworkBetter()
                s.runFor(10)
                check(s.now - start < 10_000) { "never" }
            }
            assertTrue(s.now - start in 4_000..4_010, "after ${s.now - start} ms, a sign every $signsEvery")
        }
    }

    /** Silent, back by itself, and silent again: the second silence is told as the first was. A restart may be owed all the time and nobody carries it out. */
    @Test
    fun aSecondSilenceIsToldLikeTheFirst() {
        val s = Scene().justAnswered().dark()
        for (times in 1..3) {
            s.alice.machine.hintNetworkChanged()
            s.runFor(4_010)
            assertEquals(times, s.alice.stranded())
            assertIs<PathAnswers.Silent>(s.alice.machine.answers)
            s.aliceArrives = true
            s.bobArrives = true
            s.runFor(3_000)
            assertIs<PathAnswers.InTime>(s.alice.machine.answers, "it answers again")
            s.dark()
        }
    }

    /** The data's own timer has run out. On a pair that answers that is one question, however often it comes before the answer. */
    @Test
    fun unansweredDataAsksOnce() {
        val s = Scene().justAnswered()
        val from = s.sent.size
        repeat(5) { s.alice.machine.dataUnanswered() }
        s.runFor(3_000)
        assertEquals(1, s.sent.size - from)
        assertEquals(0, s.alice.stranded())
    }

    /** And in a silence it changes nothing, as whoever asks already needs no reason. */
    @Test
    fun unansweredDataInASilenceChangesNothing() {
        val calm = Scene().justAnswered().dark().run { others(24_000) { asksAndRuns(0) } }
        val timers = Scene().justAnswered().dark().run { others(24_000) { asksAndRuns(8) } }
        assertEquals(calm, timers)
    }

    private fun Scene.asksAndRuns(timeouts: Int) {
        alice.machine.hintNetworkChanged()
        repeat(24) {
            runFor(1_000)
            if (it < timeouts) alice.machine.dataUnanswered()
        }
    }

    /** Without a hint it was five seconds after the check for consent that got no answer. */
    @Test
    fun withoutAHintARestartIsAskedForNoLaterThanItWas() {
        for (latency in listOf(0L, 20L, 150L, 300L)) {
            val s = Scene(latency).justAnswered().dark()
            val from = s.sent.size
            while (s.alice.stranded() == 0) s.runFor(10)
            assertTrue(s.now - s.sent[from] <= 5_010, "${s.now - s.sent[from]} ms at $latency")
        }
    }

    /** What the battery pays for: datagrams, and how often the machine is called. */
    @Test
    fun aHealthyIdleCallIsAsItWas() {
        val s = Scene()
        s.runFor(1_000)
        val from = s.sent.size
        s.turns = 0
        s.runFor(600_000)
        assertEquals(HEALTHY, Triple(s.sent.size - from, s.sent.drop(from).sum(), s.turns))
    }

    @Test
    fun tenMinutesOfSilenceCostHalfAMinute() {
        val s = Scene().justAnswered().dark()
        val from = s.sent.size
        s.turns = 0
        s.runFor(30_000)
        assertEquals(SILENT, s.sent.size - from to s.turns)
        assertIs<IceConnectionState.Failed>(s.alice.machine.state)
        s.turns = 0
        s.runFor(570_000)
        assertEquals(SILENT.first to 1, s.sent.size - from to s.turns, "after the consent nothing goes out and nobody wakes")
    }

    private companion object {
        const val FIRST_OF_DTLS: Byte = 23
        val PAUSES = setOf(0L, 500L, 1_000L, 2_000L, 4_000L)

        /** In ten minutes: datagrams, the sum of their times, turns. Measured before there were any questions beside those for consent. */
        val HEALTHY = Triple(120, 35_823_045L, 361)

        /** Datagrams and turns until the consent is over. With the checks for consent alone it was 6 and 8. */
        val SILENT = 20 to 23
    }
}

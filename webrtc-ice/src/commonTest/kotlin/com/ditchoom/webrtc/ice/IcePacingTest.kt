@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** How often checks are started: what the two peers agree on, and one limit for all agents (RFC 8445 section 14.2). Nobody answers here. */
class IcePacingTest {
    private val start = Instant.fromEpochSeconds(0)

    /** An agent with [pairs] addresses of its own, and when it first checked from each. */
    private inner class Checking(
        number: Int,
        limit: CheckLimit,
        private val pairs: Int = 8,
        role: IceRole = IceRole.Controlling,
    ) {
        val agent = IceAgent(role, Random(number), IceConfig(), limit = limit)
        val peer = IceAgent(IceRole.Controlled, Random(1000 + number), IceConfig())
        val first = LinkedHashMap<TransportAddress, Duration>()
        private val remote = literal("10.1.$number.1", 4000)
        private val locals = (1..pairs).map { literal("10.0.$number.$it", 4000) }

        fun handle(
            event: IceEvent,
            now: Instant,
        ) {
            for (sent in agent.handle(event, now).filterIsInstance<IceOutput.Transmit>()) first.getOrPut(sent.fromBase) { now - start }
        }

        fun begin(
            ta: Duration,
            now: Instant = start,
        ) {
            handle(IceEvent.SetRemoteCredentials(peer.localCredentials, ta), now)
            for ((i, it) in locals.withIndex()) handle(IceEvent.AddLocalCandidate(IceCandidate.host(it, localPreference = 65_535 - i)), now)
            handle(IceEvent.AddRemoteCandidate(IceCandidate.host(remote)), now)
        }

        fun close() {
            agent.close()
            peer.close()
        }
    }

    private fun run(
        agents: List<Checking>,
        until: Duration,
    ) {
        var turns = 0
        while (true) {
            val (next, agent) = agents.mapNotNull { a -> a.agent.nextDeadline(start)?.let { it to a } }.minByOrNull { it.first } ?: return
            if (next - start > until) return
            check(turns++ < 100_000) { "no progress at ${next - start}" }
            agent.handle(IceEvent.TimerFired, next)
        }
    }

    private fun intervalWith(proposed: Duration): Duration {
        val one = Checking(1, CheckLimit())
        one.begin(proposed)
        run(listOf(one), 10.seconds)
        one.close()
        return one.first.values
            .zipWithNext { a, b -> b - a }
            .also { assertEquals(7, it.size) }
            .distinct()
            .single()
    }

    @Test
    fun theLongerOfTheTwoProposalsIsUsed() {
        assertEquals(20.milliseconds, intervalWith(20.milliseconds), "both propose 20")
        assertEquals(20.milliseconds, intervalWith(5.milliseconds), "the peer is in more of a hurry")
        assertEquals(20.milliseconds, intervalWith(Duration.ZERO))
        assertEquals(100.milliseconds, intervalWith(100.milliseconds), "the peer wants it slower")
        assertEquals(50.milliseconds, intervalWith(IceConfig.UNSAID_TA), "the peer says nothing")
    }

    @Test
    fun theIntervalStaysAsLongAsTheCredentialsDo() {
        val one = Checking(1, CheckLimit())
        one.begin(20.milliseconds)
        one.handle(IceEvent.SetRemoteCredentials(one.peer.localCredentials, 500.milliseconds), start)
        run(listOf(one), 10.seconds)
        assertEquals((0..7).map { 20.milliseconds * it }, one.first.values.toList())
        one.close()
    }

    @Test
    fun aRestartBringsAnIntervalOfItsOwn() {
        val one = Checking(1, CheckLimit(), pairs = 1)
        one.begin(20.milliseconds)
        one.handle(IceEvent.Restart(IceGeneration.random(Random(7))), start)
        one.first.clear()
        one.handle(IceEvent.SetRemoteCredentials(IceGeneration.random(Random(8)).credentials, 100.milliseconds), start)
        for (i in 1..4) one.handle(IceEvent.AddLocalCandidate(IceCandidate.host(literal("10.3.0.$i", 4000))), start)
        one.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(literal("10.3.1.1", 4000))), start)
        run(listOf(one), 10.seconds)
        assertEquals((0..3).map { 100.milliseconds * it }, one.first.values.toList())
        one.close()
    }

    @Test
    fun allAgentsTogetherStartOneCheckEveryFiveMilliseconds() {
        val limit = CheckLimit()
        val agents = (1..20).map { Checking(it, limit) }
        for (a in agents) a.begin(20.milliseconds)
        run(agents, 10.seconds)
        val all = agents.flatMap { it.first.values }.sorted()
        assertEquals((0 until 160).map { 5.milliseconds * it }, all, "one after the other and no turn unused")
        // Nobody waits for the whole list of another one.
        for (round in 0..7) {
            val times = agents.map { it.first.values.elementAt(round) }
            assertTrue(times.max() - times.min() < 100.milliseconds, "round $round: $times")
        }
        for (a in agents) a.close()
    }

    /** One that ends while it waits leaves its turn unused, and no more than that. */
    @Test
    fun anAgentThatEndsHoldsUpNobody() {
        val limit = CheckLimit()
        val agents = (1..10).map { Checking(it, limit) }
        for (a in agents) a.begin(20.milliseconds)
        run(agents, 20.milliseconds)
        val rest = agents.drop(5)
        for (a in agents.take(5)) a.close()
        run(rest, 10.seconds)
        val all = rest.flatMap { it.first.values }.sorted().filter { it > 50.milliseconds }
        assertTrue(all.zipWithNext { a, b -> b - a }.all { it == 5.milliseconds }, "$all")
        for (a in rest) a.close()
    }

    /** What answers the peer does not wait, and the checks of the lists wait for it. */
    @Test
    fun aTriggeredCheckGoesAtOnceAndTakesATurn() {
        val limit = CheckLimit()
        val busy = Checking(1, limit)
        busy.begin(Duration.ZERO)
        val asked = Checking(2, limit, pairs = 1)
        val now = start + 60.milliseconds
        run(listOf(busy), 59.milliseconds)
        val before = busy.first.size
        assertEquals(3, before)
        limit.take(now)
        asked.begin(20.milliseconds, now)
        assertEquals(emptyMap(), asked.first.toMap())
        val checks = asked.peer
        checks.handle(IceEvent.SetRemoteCredentials(asked.agent.localCredentials), now)
        checks.handle(IceEvent.AddLocalCandidate(IceCandidate.host(literal("10.1.2.1", 4000))), now)
        checks.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(literal("10.0.2.1", 4000))), now)
        val request = checks.handle(IceEvent.TimerFired, now).filterIsInstance<IceOutput.Transmit>().single()
        asked.handle(IceEvent.DatagramReceived(request.to, request.fromBase, request.data), now)
        assertEquals(60.milliseconds, asked.first.values.single(), "at once")
        run(listOf(busy), 100.milliseconds)
        assertEquals(70.milliseconds, busy.first.values.elementAt(before), "after the two turns taken at 60")
        busy.close()
        asked.close()
    }

    /** A peer that sends valid checks from one address after the other, and when each was asked back. */
    private inner class Asking(
        number: Int,
        limit: CheckLimit,
    ) {
        val asked = Checking(number, limit, pairs = 1, role = IceRole.Controlled)
        private val number = number
        private var sent = 0

        fun begin(now: Instant) {
            asked.handle(IceEvent.SetRemoteCredentials(asked.peer.localCredentials, 20.milliseconds), now)
            asked.handle(IceEvent.AddLocalCandidate(IceCandidate.host(literal("10.0.$number.1", 4000))), now)
        }

        /** One more address asks. Whether it was asked back at once. */
        fun ask(now: Instant): Boolean {
            val peer = IceAgent(IceRole.Controlling, Random(1), IceConfig(), IceGeneration(asked.peer.localCredentials))
            peer.handle(IceEvent.SetRemoteCredentials(asked.agent.localCredentials), now)
            peer.handle(IceEvent.AddLocalCandidate(IceCandidate.host(literal("10.1.$number.1", 10_000 + sent++))), now)
            peer.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(literal("10.0.$number.1", 4000))), now)
            val check = peer.handle(IceEvent.TimerFired, now).filterIsInstance<IceOutput.Transmit>().single()
            val out = asked.agent.handle(IceEvent.DatagramReceived(check.to, check.fromBase, check.data), now)
            peer.close()
            return out.filterIsInstance<IceOutput.Transmit>().any { it.isRequest }
        }

        private val IceOutput.Transmit.isRequest get() =
            (StunMessage.decode(data.slice()) as StunDecodeResult.Success).message.messageType.stunClass == StunClass.Request
    }

    /** The answers to the peers of five sessions take turns too, and the first check of another waits for one interval at most. */
    @Test
    fun eachSessionHasItsShareOfTheLimit() {
        val limit = CheckLimit()
        val asking = (1..5).map { Asking(it, limit) }
        for (a in asking) a.begin(start)
        for (ms in 0 until 2_000 step 5) for (a in asking) a.ask(start + ms.milliseconds)
        val now = start + 2.seconds
        val one = Checking(9, limit)
        one.begin(20.milliseconds, now)
        run(listOf(one), 10.seconds)
        val times = one.first.values.map { it - 2.seconds }
        assertEquals(8, times.size)
        assertTrue(times.first() <= 30.milliseconds, "$times")
        one.close()
        for (a in asking) a.asked.close()
    }

    /** A stall on the way brings all checks of a peer with many addresses together. */
    @Test
    fun manyChecksThatComeTogetherAreEachAnsweredWithOneAtOnce() {
        val one = Asking(1, CheckLimit())
        one.begin(start)
        assertEquals(32, (1..32).count { one.ask(start) })
        one.asked.close()
    }

    @Test
    fun aPeerThatKeepsToTheIntervalIsAlwaysAskedBackAtOnce() {
        val one = Asking(1, CheckLimit())
        one.begin(start)
        assertEquals(500, (1..500).count { one.ask(start + 20.milliseconds * it) })
        one.asked.close()
    }

    /** What is more than an agent's share is not lost: it goes with the checks of its list, one for each interval. */
    @Test
    fun whatIsMoreThanTheShareGoesAtTheIntervalOfTheOthers() {
        val one = Asking(1, CheckLimit())
        one.begin(start)
        assertEquals(32, (1..42).count { one.ask(start) })
        val asked = ArrayList<Pair<TransportAddress, Duration>>()
        while (true) {
            val next = one.asked.agent.nextDeadline(start) ?: break
            if (next - start > 400.milliseconds) break
            val sent = one.asked.agent.handle(IceEvent.TimerFired, next)
            for (check in sent.filterIsInstance<IceOutput.Transmit>()) asked += check.to to next - start
        }
        assertEquals((10_032..10_041).toList(), asked.map { it.first.port.toInt() }.sorted())
        assertTrue(asked.zipWithNext { a, b -> b.second - a.second }.all { it == 20.milliseconds }, "$asked")
        one.asked.close()
    }
}

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** How much an agent takes from its peer, and which answers to its checks count. */
class IceLimitsTest {
    private val start = Instant.fromEpochSeconds(0)
    private var now = start

    private fun agent(
        role: IceRole,
        seed: Int,
        config: IceConfig = IceConfig(),
    ) = IceAgent(role, Random(seed), config)

    private fun address(
        ip: String,
        port: Int,
    ): TransportAddress = literal(ip, port)

    private fun host(index: Int) = IceCandidate.host(address("10.${index / 250 + 1}.0.${index % 250 + 1}", 5000))

    /** Lets every timer of [agent] fire until [seconds] have passed; nobody answers. */
    private fun IceAgent.checksSentWithin(seconds: Int): Set<TransportAddress> {
        val sent = LinkedHashSet<TransportAddress>()
        while (true) {
            now = nextDeadline(now)?.takeIf { it - start < seconds.seconds } ?: return sent
            sent += handle(IceEvent.TimerFired, now).filterIsInstance<IceOutput.Transmit>().map { it.to }
        }
    }

    @Test
    fun a_generation_keeps_a_hundred_signaled_candidates_and_reports_the_others() {
        val alice = agent(IceRole.Controlling, 1)
        val bob = agent(IceRole.Controlled, 2)
        alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(address("10.0.0.1", 4000))), now)
        alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
        val reported =
            (0 until 4000).sumOf { i ->
                alice.handle(IceEvent.AddRemoteCandidate(host(i)), now).count { it is IceOutput.RemoteCandidateDiscarded }
            }
        assertEquals(3900, reported)
        assertTrue(alice.checksSentWithin(29).size <= 100)
        alice.close()
        bob.close()
    }

    /** RFC 8445 section 6.1.2.5. Three addresses here and a hundred there are three hundred pairs. */
    @Test
    fun no_more_than_a_hundred_pairs_are_looked_at_or_as_many_as_the_application_says() {
        for ((config, most) in listOf(IceConfig() to 100, IceConfig(mostPairs = 12) to 12)) {
            now = start
            val alice = IceAgent(IceRole.Controlling, Random(1), config)
            val bob = agent(IceRole.Controlled, 2)
            alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
            for (i in 1..3) alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(address("10.0.0.$i", 4000))), now)
            for (i in 0 until 100) alice.handle(IceEvent.AddRemoteCandidate(host(i)), now)
            val pairs = alice.pairsCheckedWithin(39)
            assertEquals(most, pairs.size)
            assertEquals(3, pairs.map { it.first }.toSet().size, "each address of ours is tried")
            alice.close()
            bob.close()
        }
    }

    private fun IceAgent.pairsCheckedWithin(seconds: Int): Set<Pair<TransportAddress, TransportAddress>> {
        val sent = LinkedHashSet<Pair<TransportAddress, TransportAddress>>()
        while (true) {
            now = nextDeadline(now)?.takeIf { it - start < seconds.seconds } ?: return sent
            sent += handle(IceEvent.TimerFired, now).filterIsInstance<IceOutput.Transmit>().map { it.fromBase to it.to }
        }
    }

    /** All places are taken by pairs that are being checked, and the peer comes over another one: that one works, so it gets a place. */
    @Test
    fun a_pair_the_peer_comes_over_has_a_place_among_a_hundred() {
        val alice = agent(IceRole.Controlling, 1)
        val bob = agent(IceRole.Controlled, 2)
        val at = address("10.0.0.1", 4000)
        alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
        alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(at)), now)
        repeat(100) { alice.handle(IceEvent.AddRemoteCandidate(host(it)), now) }
        alice.checksSentWithin(10)
        val from = address("192.0.2.7", 9)
        val answers = alice.handle(IceEvent.DatagramReceived(at, from, bob.firstCheck(alice, at)), now)
        assertEquals(2, answers.filterIsInstance<IceOutput.Transmit>().count { it.to == from }, "an answer and a check of our own")
        assertEquals(100, alice.pairsCheckedWithin(39).size)
        alice.close()
        bob.close()
    }

    /** The relay has the lowest priority and is the way that always works, also between hosts with many addresses. */
    @Test
    fun the_relay_is_tried_also_among_many_pairs() {
        val alice = agent(IceRole.Controlling, 1)
        val bob = agent(IceRole.Controlled, 2)
        for (i in 1..8) alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(address("10.0.0.$i", 4000))), now)
        alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
        val relay = address("203.0.113.9", 49160)
        alice.handle(
            IceEvent.AddRemoteCandidate(
                IceCandidate.Relayed(
                    address = relay,
                    component = ComponentId.Rtp,
                    transport = IceTransport.Udp,
                    foundation = Foundation.of(CandidateType.Relayed, relay.ip(), null, IceTransport.Udp),
                    priority = IceCandidate.computePriority(CandidateType.Relayed, ComponentId.Rtp),
                    relatedAddress = address("192.0.2.1", 1),
                ),
            ),
            now,
        )
        for (i in 0 until 40) alice.handle(IceEvent.AddRemoteCandidate(host(i)), now)
        assertTrue(relay in alice.checksSentWithin(29), "the relay is checked")
        alice.close()
        bob.close()
    }

    /** A check that carries our password is worth more than any signaled candidate. */
    @Test
    fun a_peer_that_reaches_us_is_learned_also_when_the_list_is_full() {
        val alice = agent(IceRole.Controlled, 1)
        val bob = agent(IceRole.Controlling, 2)
        val at = address("10.0.0.1", 4000)
        alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(at)), now)
        alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
        repeat(100) { alice.handle(IceEvent.AddRemoteCandidate(host(it)), now) }
        val check = bob.firstCheck(alice, at)
        for (port in 1..150) alice.handle(IceEvent.DatagramReceived(at, address("192.0.2.7", port), check.slice()), now)
        assertTrue(alice.isPeerAddress(address("192.0.2.7", 150)), "the latest source is the peer's")
        assertFalse(alice.isPeerAddress(address("192.0.2.7", 1)), "sources are not collected without end")
        alice.close()
        bob.close()
    }

    /** The peer's answer shows as much as its own check does: only it knows its password. */
    @Test
    fun an_address_is_the_peers_when_a_check_or_an_answer_from_it_verified() {
        val alice = agent(IceRole.Controlling, 1)
        val bob = agent(IceRole.Controlled, 2)
        val at = address("10.0.0.1", 4000)
        val peer = address("10.0.0.2", 5000)
        bob.handle(IceEvent.AddLocalCandidate(IceCandidate.host(peer)), now)
        alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(at)), now)
        alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
        val check =
            (
                alice.handle(
                    IceEvent.AddRemoteCandidate(IceCandidate.host(peer)),
                    now,
                ) + alice.handle(IceEvent.TimerFired, now)
            ).transmitted()
        assertFalse(alice.isPeerAddress(peer), "signaled and asked")
        val answer = bob.handle(IceEvent.DatagramReceived(peer, at, check.slice()), now).transmitted()
        assertTrue(bob.isPeerAddress(at), "its check verified")
        alice.handle(IceEvent.DatagramReceived(at, address("10.0.0.3", 5000), answer.slice()), now)
        assertFalse(alice.isPeerAddress(address("10.0.0.3", 5000)), "an answer from elsewhere")
        alice.handle(IceEvent.DatagramReceived(at, peer, answer.slice()), now)
        assertTrue(alice.isPeerAddress(peer), "its answer verified")
        alice.close()
        bob.close()
    }

    /**
     * The first pair that answers carries the data until one is nominated. A peer that only answers, because it has our candidates not yet or is a lite one,
     * has not reached us over it, so nothing but its answer speaks for it when better pairs come than there is room for.
     */
    @Test
    fun a_pair_that_has_answered_does_not_make_room() {
        val at = address("10.0.0.1", 4000)
        val answering = address("10.0.0.2", 5000)
        val alice = agent(IceRole.Controlled, 1, IceConfig(mostPairs = 4))
        val bob = agent(IceRole.Controlling, 2)
        bob.handle(IceEvent.AddLocalCandidate(IceCandidate.host(answering, localPreference = 1)), now)
        alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(at)), now)
        alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
        alice.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(answering, localPreference = 1)), now)
        val check = alice.handle(IceEvent.TimerFired, now).transmitted()
        val answer = bob.handle(IceEvent.DatagramReceived(answering, at, check.slice()), now).transmitted()
        alice.handle(IceEvent.DatagramReceived(at, answering, answer.slice()), now)
        for (port in 1..20) alice.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(address("192.0.2.7", port))), now)
        alice.handle(IceEvent.TimerFired, now)
        assertEquals(answering, assertIs<DataCarrier.Riding>(alice.carrier()).pair.remote.address)
        alice.close()
        bob.close()
    }

    /** An answer to a check that was sent twice does not say to which it belongs. */
    @Test
    fun the_round_trip_is_measured_by_checks_that_were_sent_once() {
        for (lost in 0..3) {
            var sent = 0
            val two = TwoAgents(latency = 20.milliseconds) { _, _ -> sent++ >= lost }
            two.signal(listOf(IceCandidate.host(address("10.0.0.1", 4000))), listOf(IceCandidate.host(address("10.0.0.2", 5000))))
            assertEquals(RoundTrip.NotMeasured, two.alice.roundTrip)
            assertTrue(two.run(20.seconds) { two.alice.isConnected && two.bob.isConnected })
            two.run(10.seconds) { false } // consent checks, each sent once
            for (agent in listOf(
                two.alice,
                two.bob,
            )) {
                assertEquals(40.milliseconds, assertIs<RoundTrip.Measured>(agent.roundTrip).time, "$lost lost")
            }
            two.close()
        }
    }

    /** The peer nominates once: whoever forgets that address has no pair to go on with. */
    @Test
    fun a_nominated_address_is_not_the_one_that_makes_room() {
        val alice = agent(IceRole.Controlled, 1)
        val bob = agent(IceRole.Controlling, 2)
        val at = address("10.0.0.1", 4000)
        val nominated = address("192.0.2.7", 1)
        alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(at)), now)
        bob.handle(IceEvent.AddLocalCandidate(IceCandidate.host(nominated)), now)
        bob.handle(IceEvent.SetRemoteCredentials(alice.localCredentials), now)
        // A copy: it comes 150 times, and the agent takes its buffer back when the answer is there.
        val check =
            (
                bob.handle(
                    IceEvent.AddRemoteCandidate(IceCandidate.host(at)),
                    now,
                ) + bob.handle(IceEvent.TimerFired, now)
            ).transmitted().copied()
        val answer = alice.handle(IceEvent.DatagramReceived(at, nominated, check.slice()), now).transmitted()
        val nomination = bob.handle(IceEvent.DatagramReceived(nominated, at, answer.slice()), now).transmitted()
        alice.handle(IceEvent.DatagramReceived(at, nominated, nomination.slice()), now)
        for (port in 2..150) alice.handle(IceEvent.DatagramReceived(at, address("192.0.2.7", port), check.slice()), now)
        assertTrue(alice.isPeerAddress(nominated), "the nominated address is kept")

        // The peer's credentials come last, and its nomination still holds.
        alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
        while (alice.selectedPair() == null) {
            now = alice.nextDeadline(now)?.takeIf { it - start < 20.seconds } ?: break
            for (sent in alice.handle(IceEvent.TimerFired, now).filterIsInstance<IceOutput.Transmit>()) {
                if (sent.to != nominated) continue
                val back = bob.handle(IceEvent.DatagramReceived(nominated, at, sent.data.slice()), now).transmitted()
                alice.handle(IceEvent.DatagramReceived(at, nominated, back.slice()), now)
            }
        }
        assertEquals(nominated, alice.selectedPair()?.remote?.address)
        alice.close()
        bob.close()
    }

    private fun ReadBuffer.copied(): ReadBuffer {
        val bytes = slice()
        return BufferFactory.Default.allocate(bytes.remaining().bytes).apply {
            write(bytes)
            resetForRead()
        }
    }

    private fun List<IceOutput>.transmitted(): ReadBuffer = filterIsInstance<IceOutput.Transmit>().first().data

    private fun IceAgent.selectedPair(): CandidatePair? =
        when (val s = state) {
            is IceConnectionState.Connected -> s.selected
            is IceConnectionState.Completed -> s.selected
            else -> null
        }

    /** RFC 8489 section 9.1.4: an answer without a valid MESSAGE-INTEGRITY is discarded as if it had never come. */
    @Test
    fun an_answer_that_does_not_verify_changes_nothing() {
        for (wrong in listOf(StunClass.ErrorResponse to 487, StunClass.ErrorResponse to 400, StunClass.SuccessResponse to 0)) {
            for (signed in listOf(true, false)) {
                val alice = agent(IceRole.Controlling, 1)
                val bob = agent(IceRole.Controlled, 2)
                val at = address("10.0.0.1", 4000)
                val peer = address("10.0.0.2", 5000)
                bob.handle(IceEvent.AddLocalCandidate(IceCandidate.host(peer)), now)
                bob.handle(IceEvent.SetRemoteCredentials(alice.localCredentials), now)
                alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(at)), now)
                alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now)
                val check =
                    (alice.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(peer)), now) + alice.handle(IceEvent.TimerFired, now))
                        .filterIsInstance<IceOutput.Transmit>()
                        .single()
                        .data
                val id = (StunMessage.decode(check.slice()) as StunDecodeResult.Success).message.transactionId
                val builder = StunMessageBuilder.of(wrong.first, StunMethod.Binding, id)
                if (wrong.second != 0) builder.add(RawAttribute.ofErrorCode(StunErrorCode(wrong.second, "x")))
                if (signed) builder.addMessageIntegrity(utf8Buffer("another password"))
                alice.handle(IceEvent.DatagramReceived(at, peer, builder.addFingerprint().encode()), now)
                assertEquals(IceRole.Controlling, alice.role, "$wrong signed=$signed")

                // The peer's own answer still counts: the pair is valid and gets nominated.
                val answer =
                    bob
                        .handle(
                            IceEvent.DatagramReceived(peer, at, check.slice()),
                            now,
                        ).filterIsInstance<IceOutput.Transmit>()
                        .first()
                val next = alice.handle(IceEvent.DatagramReceived(at, peer, answer.data), now).filterIsInstance<IceOutput.Transmit>()
                assertIs<IceOutput.Transmit>(next.firstOrNull(), "$wrong signed=$signed: the nomination follows")
                alice.close()
                bob.close()
            }
        }
    }

    private fun IceAgent.firstCheck(
        of: IceAgent,
        at: TransportAddress,
    ): ReadBuffer {
        handle(IceEvent.AddLocalCandidate(IceCandidate.host(address("10.9.9.9", 9))), now)
        handle(IceEvent.SetRemoteCredentials(of.localCredentials), now)
        return (handle(IceEvent.AddRemoteCandidate(IceCandidate.host(at)), now) + handle(IceEvent.TimerFired, now))
            .filterIsInstance<IceOutput.Transmit>()
            .first()
            .data
    }
}

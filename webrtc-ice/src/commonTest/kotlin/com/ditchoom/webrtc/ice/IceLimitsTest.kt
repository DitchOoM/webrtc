@file:OptIn(ExperimentalTime::class, ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.webrtc.ice.vnet.utf8Buffer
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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** How much an agent takes from its peer (RFC 8445 section 6.1.2.5), and which answers to its checks count. */
class IceLimitsTest {
    private val start = Instant.fromEpochSeconds(0)
    private var now = start

    private fun agent(
        role: IceRole,
        seed: Int,
    ) = IceAgent(role, Random(seed), IceConfig())

    private fun address(
        ip: String,
        port: Int,
    ): TransportAddress = SocketAddress.ofLiteral(ip, port).toTransportAddress()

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

    /** Many addresses on both sides make more pairs than an agent keeps. The relay has the lowest priority and is the way that always works. */
    @Test
    fun the_relay_stays_among_the_pairs_when_there_are_too_many() {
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

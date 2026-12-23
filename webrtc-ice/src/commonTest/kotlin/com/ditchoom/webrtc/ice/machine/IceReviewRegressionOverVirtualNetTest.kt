@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.ice.CandidateType
import com.ditchoom.webrtc.ice.ComponentId
import com.ditchoom.webrtc.ice.Foundation
import com.ditchoom.webrtc.ice.IceAttributes
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceCredentials
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IcePassword
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.IceTransport
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Regression fixtures for the defects the adversarial review confirmed, each pinned where it lives now: the role-conflict
 * inversion, the MESSAGE-INTEGRITY splice, the typed NoCandidatePairs liveness backstop and the "nomination that can never complete
 * ends in a terminal state, never a hang" invariant.
 */
class IceReviewRegressionOverVirtualNetTest : IceWorlds() {
    private fun utf8(text: String): ReadBuffer {
        val buffer = BufferFactory.Default.allocate(text.encodeToByteArray().size.bytes, ByteOrder.BIG_ENDIAN)
        buffer.writeText(text, Utf8.Lenient)
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun controlledAgainstControlledGlareConvergesToExactlyOneControllingAgent() {
        // Both agents start Controlled (reachable on restart, or without JSEP). RFC 8445 section 7.3.1.1: the larger tie-breaker ends
        // up controlling. The inverted comparison thrashed and never converged.
        val net = VirtualDatagramNet(factory)
        val a = v4(0, 1, 4000)
        val b = v4(0, 2, 5000)
        val alice = peer(net, IceRole.Controlled, 10, listOf(a), upperA, upperB)
        val bob = peer(net, IceRole.Controlled, 20, listOf(b), upperB, upperA)
        alice.machine.setRemoteCredentials(bob.machine.localCredentials)
        bob.machine.setRemoteCredentials(alice.machine.localCredentials)
        alice.machine.addRemoteCandidate(IceCandidate.host(b))
        bob.machine.addRemoteCandidate(IceCandidate.host(a))
        val w = World(net, alice, bob)
        assertTrue(w.run { w.bothConnected() }, "alice ${alice.machine.state} bob ${bob.machine.state}")
        assertNotEquals(alice.agent.role, bob.agent.role, "exactly one agent ends up controlling: ${alice.agent.role} ${bob.agent.role}")
    }

    @Test
    fun controllingAgainstControllingGlareIsResolvedByTheTieBreakerAndTheyStillConvergeOnOnePair() {
        // Both agents believe they control (a double offer): the larger tie-breaker keeps the role, the other switches.
        val net = VirtualDatagramNet(factory)
        val a = v4(0, 1, 4000)
        val b = v4(0, 2, 5000)
        val alice = peer(net, IceRole.Controlling, 100, listOf(a), upperA, upperB)
        val bob = peer(net, IceRole.Controlling, 200, listOf(b), upperB, upperA)
        alice.machine.setRemoteCredentials(bob.machine.localCredentials)
        bob.machine.setRemoteCredentials(alice.machine.localCredentials)
        alice.machine.addRemoteCandidate(IceCandidate.host(b))
        bob.machine.addRemoteCandidate(IceCandidate.host(a))
        val w = World(net, alice, bob)
        assertTrue(
            w.run {
                w.bothConnected() && alice.selected != null && bob.selected != null
            },
            "alice ${alice.machine.state} bob ${bob.machine.state}",
        )
        assertNotEquals(alice.agent.role, bob.agent.role, "exactly one agent ends up controlling")
        assertEquals(alice.selected!!.local.base, bob.selected!!.remote.address)
        assertEquals(alice.selected!!.remote.address, bob.selected!!.local.base)
    }

    @Test
    fun aUseCandidateSplicedAfterMessageIntegrityIsNotTrusted() {
        // A man in the middle (RFC 8489 section 14.5): a legitimately keyed check with USE-CANDIDATE appended after MESSAGE-INTEGRITY and a
        // recomputed, unkeyed FINGERPRINT. Both verify, but the agent reads only the part MI covers, so the splice must be invisible.
        val txid = TransactionId.fresh()
        val spliced =
            StunMessageBuilder
                .of(StunClass.Request, StunMethod.Binding, txid)
                .addText(StunAttributeType.Username, "bob:alice")
                .addUInt(IceAttributes.PRIORITY, IceCandidate.computePriority(CandidateType.PeerReflexive, ComponentId.Rtp).toUInt())
                .addULong(IceAttributes.ICE_CONTROLLING, 1uL)
                .addMessageIntegrity(utf8("s3cret"))
                .addFlag(IceAttributes.USE_CANDIDATE)
                .addFingerprint()
                .encode()
        val message = (StunMessage.decode(spliced) as StunDecodeResult.Success).message
        assertTrue(message.verifyMessageIntegrity(utf8("s3cret")), "the spliced message still has a valid MI")
        assertTrue(message.verifyFingerprint(), "and a valid (unkeyed) FINGERPRINT")
        assertTrue(message.attributes.any { it.type == IceAttributes.USE_CANDIDATE }, "USE-CANDIDATE is on the wire")
        val covered = message.attributesCoveredByMessageIntegrity()!!
        assertFalse(covered.any { it.type == IceAttributes.USE_CANDIDATE }, "but is not in the part the agent reads")
    }

    @Test
    fun noCompatibleCandidatesEndsInNoCandidatePairsAndNotAHang() {
        // Remote credentials and a cross-family remote candidate (our v4 end against a v6 one): they never pair (RFC 8445 section 6.1.2.2),
        // the checklist stays empty and the agent must fail with the typed reason.
        val net = VirtualDatagramNet(factory)
        val alice =
            peer(
                net,
                IceRole.Controlling,
                1,
                listOf(v4(0, 1, 4000)),
                upperA,
                upperB,
                IceConfig(bufferFactory = factory, establishmentTimeout = 5.seconds),
            )
        alice.machine.setRemoteCredentials(IceCredentials.random(Random(99)))
        alice.machine.addRemoteCandidate(ipv6Candidate())
        assertTrue(
            net.run(listOf(alice.host), limit = Nanos(60_000 * MS)) {
                alice.machine.state is IceConnectionState.Failed
            },
            "${alice.machine.state}",
        )
        assertEquals(IceConnectionState.Failed(IceFailureReason.NoCandidatePairs), alice.machine.state)
    }

    @Test
    fun aNominationThatCanNeverCompleteReachesATerminalState() {
        // A peer that answers ordinary checks, so the pair validates, but never confirms nomination: the controlling agent must not wedge on
        // the nomination in flight.
        val net = VirtualDatagramNet(factory)
        val a = v4(0, 1, 4000)
        val b = v4(0, 2, 5000)
        val alice =
            peer(
                net,
                IceRole.Controlling,
                1,
                listOf(a),
                upperA,
                upperB,
                IceConfig(bufferFactory = factory, establishmentTimeout = 8.seconds),
            )
        val scripted = DropNominationPeer(b.toPeerKey(), "peerpass")
        val peerHost = DatagramHost(scripted, factory)
        peerHost.add(b.toPeerKey(), net.link(b.toPeerKey()))
        alice.machine.setRemoteCredentials(IceCredentials(Ufrag("peer"), IcePassword("peerpass")))
        alice.machine.addRemoteCandidate(IceCandidate.host(b))
        val ended =
            net.run(listOf(alice.host, peerHost), limit = Nanos(120_000 * MS)) {
                alice.machine.state.let { it is IceConnectionState.Failed || it is IceConnectionState.Completed }
            }
        assertTrue(ended, "the agent reaches a terminal state instead of hanging on an un-completable nomination: ${alice.machine.state}")
    }

    /** Answers ordinary connectivity checks with a valid success response and drops any check that carries USE-CANDIDATE. */
    private class DropNominationPeer(
        private val local: PeerKey,
        private val password: String,
    ) : DatagramMachine {
        private class Answer(
            val to: PeerKey,
            val bytes: ReadBuffer,
        )

        private val answers = ArrayList<Answer>()

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            val from = d.from
            val payload = d.payload
            val message = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
            if (message.messageType.stunClass != StunClass.Request || message.messageType.method != StunMethod.Binding) return
            if (message.firstOrNull(IceAttributes.USE_CANDIDATE) != null) return // never confirm nomination
            val mapped = from.toTransportAddress()
            val keyBuffer = BufferFactory.Default.allocate(password.length.bytes, ByteOrder.BIG_ENDIAN)
            keyBuffer.writeText(password, Utf8.Lenient)
            keyBuffer.resetForRead()
            answers +=
                Answer(
                    from,
                    StunMessageBuilder
                        .of(StunClass.SuccessResponse, StunMethod.Binding, message.transactionId)
                        .add(RawAttribute.ofXorMappedAddress(mapped, message.transactionId))
                        .addMessageIntegrity(keyBuffer)
                        .addFingerprint()
                        .encode(),
                )
        }

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            val iterator = answers.iterator()
            while (iterator.hasNext()) {
                val answer = iterator.next()
                val buffer = out.buffer(local)
                buffer.write(answer.bytes)
                if (out.cut(answer.to) == Put.Taken) iterator.remove() else break
            }
            return DatagramWake.Idle
        }
    }

    private fun ipv6Candidate(): IceCandidate =
        IceCandidate.Host(
            address = TransportAddress(IpAddress.V6(0uL, 1uL), 5000u),
            component = ComponentId.Rtp,
            transport = IceTransport.Udp,
            foundation = Foundation.of(CandidateType.Host, "::1", serverIp = null, transport = IceTransport.Udp),
            priority = IceCandidate.computePriority(CandidateType.Host, ComponentId.Rtp),
        )
}

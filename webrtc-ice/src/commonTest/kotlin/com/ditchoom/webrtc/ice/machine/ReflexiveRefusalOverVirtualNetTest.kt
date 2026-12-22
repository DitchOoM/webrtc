@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.ReflexiveAnswer
import com.ditchoom.webrtc.ice.ReflexiveFailure
import com.ditchoom.webrtc.ice.ReflexiveMachine
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a refused send does to a server-reflexive question, on the virtual net. The old driver gave up at the first refusal that
 * said "payload too large" and kept retransmitting on every other reason; the machine treats every refusal as a hint (the layer
 * above is told, the question runs to the end of its own budget), so a link that refuses everything ends the question the same way
 * a silent server does, and never hangs.
 */
class ReflexiveRefusalOverVirtualNetTest {
    private val factory = BufferFactory.Default

    private fun v4(
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((10 shl 24) or d).toUInt()), port.toUShort())

    private val client = v4(1, 5000)
    private val server = v4(90, 3478)

    private class Counting(
        private val inner: DatagramMachine,
    ) : DatagramMachine by inner {
        var refusals = 0
            private set

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) {
            refusals++
            inner.onPeerRefused(peer, on, why, now)
        }
    }

    private class Idle : DatagramMachine {
        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: com.ditchoom.buffer.ReadBuffer,
            mark: com.ditchoom.io.datagram.Ecn,
            now: Nanos,
        ) = Unit

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = DatagramWake.Idle
    }

    private fun answerWith(mtu: Int?): Triple<ReflexiveAnswer, Int, VirtualDatagramNet> {
        val net = VirtualDatagramNet(factory)
        val upper = Counting(Idle())
        val reflexive = ReflexiveMachine(upper, factory)
        val clientHost = DatagramHost(reflexive, factory)
        val clientLink = net.link(client.toPeerKey())
        if (mtu != null) clientLink.lowerMtu(mtu)
        clientHost.add(client.toPeerKey(), clientLink)
        val serverHost = DatagramHost(StunServerMachine(), factory)
        serverHost.add(server.toPeerKey(), net.link(server.toPeerKey()))
        reflexive.ask(client.toPeerKey(), server.toPeerKey())
        assertTrue(net.run(listOf(clientHost, serverHost), limit = Nanos(300_000 * MS)) { reflexive.hasAnswers }, "the question ended")
        lateinit var answer: ReflexiveAnswer
        reflexive.drain { answer = it }
        return Triple(answer, upper.refusals, net)
    }

    @Test
    fun a_link_that_refuses_every_request_as_too_large_ends_the_question_with_no_response_after_retransmitting() {
        val (answer, refusals, net) = answerWith(mtu = 10)
        val missing = assertIs<ReflexiveAnswer.Missing>(answer)
        assertEquals(ReflexiveFailure.NoResponse, missing.why)
        assertTrue(refusals > 1, "every refusal reached the layer above and the request was offered again: $refusals")
        assertEquals(0, net.takenCount, "nothing crossed the net")
    }

    @Test
    fun the_same_question_on_a_link_that_takes_it_is_answered_with_the_mapped_address() {
        val (answer, refusals, _) = answerWith(mtu = null)
        assertEquals(client, assertIs<ReflexiveAnswer.Mapped>(answer).mapped)
        assertEquals(0, refusals)
    }
}

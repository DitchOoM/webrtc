@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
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
 * What a refused send does to a server-reflexive question, on the virtual net: a permanent refusal ends the question with a named
 * reason, and a link that takes the request answers it.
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
        ) {
            refusals++
            inner.onPeerRefused(peer, on, why, now)
        }
    }

    private class Idle : DatagramMachine {
        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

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
        ): DatagramWake = DatagramWake.Idle
    }

    private fun answerWith(
        mtu: Int?,
        limit: Nanos = Nanos(300_000 * MS),
    ): Triple<ReflexiveAnswer, Int, VirtualDatagramNet> {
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
        assertTrue(net.run(listOf(clientHost, serverHost), limit = limit) { reflexive.hasAnswers }, "the question ended")
        lateinit var answer: ReflexiveAnswer
        reflexive.drain { answer = it }
        return Triple(answer, upper.refusals, net)
    }

    /**
     * RED against the machine: a refusal that says the request can never fit (the payload is larger than the path takes) is
     * permanent, and the question ends at once with a reason that names it. The old driver stopped at the first such refusal and
     * reported a typed send failure; the machine retransmits to the end of its budget and reports NoResponse, so the cause is lost.
     */
    @Test
    fun a_permanent_refusal_ends_the_question_at_once_and_names_the_refusal_and_not_a_silent_server() {
        val (answer, refusals, net) = answerWith(mtu = 10, limit = Nanos(2_000 * MS))
        val missing = assertIs<ReflexiveAnswer.Missing>(answer)
        assertTrue(missing.why !is ReflexiveFailure.NoResponse, "the refusal is named, not reported as a server that did not answer")
        assertEquals(1, refusals, "the request is not offered again after a permanent refusal")
        assertEquals(0, net.takenCount, "nothing crossed the net")
    }

    @Test
    fun the_same_question_on_a_link_that_takes_it_is_answered_with_the_mapped_address() {
        val (answer, refusals, _) = answerWith(mtu = null)
        assertEquals(client, assertIs<ReflexiveAnswer.Mapped>(answer).mapped)
        assertEquals(0, refusals)
    }
}

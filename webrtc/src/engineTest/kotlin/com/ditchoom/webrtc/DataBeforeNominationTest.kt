package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedIceNetwork
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** DTLS and SCTP begin on the first pair that has answered a check (RFC 8445 section 12.1), and the nomination may find another one. */
class DataBeforeNominationTest {
    /** One datagram as it left, with the ports of its two ends; each address has a port of its own. */
    private class Left(
        val from: Int,
        val to: Int,
        val at: Long,
        val bytes: ByteArray,
    ) {
        private val type = bytes[0].toInt() * 256 + bytes[1]
        val isData = bytes[0] !in 0..3
        val isRequest = type == 0x0001
        val isAnswer = type == 0x0101
        val isHandshake = bytes[0].toInt() == 22 || bytes[0].toInt() and 0xE3 == 0x22
        val pair = setOf(from, to)

        /** A check with USE-CANDIDATE, an attribute without a value: walks the attributes behind the 20 bytes of the header. */
        val nominates: Boolean
            get() {
                fun number(i: Int) = (bytes[i].toInt() and 0xFF) * 256 + (bytes[i + 1].toInt() and 0xFF)
                var i = 20
                while (isRequest && i + 4 <= bytes.size) {
                    if (number(i) == 0x0025) return true
                    i += 4 + (number(i + 2) + 3) / 4 * 4
                }
                return false
            }
    }

    private class Outcome(
        val arrivedAt: Long,
        val wire: List<Left>,
    ) {
        /** The pairs the handshake used, in order. */
        val handshakeOver = wire.filter { it.isHandshake }.map { it.pair }.distinct()
    }

    /** Two hosts with two addresses each. [loses] decides, with everything that left before; what it takes never arrives. */
    private fun run(
        latencyMillis: Long,
        loses: (Left, List<Left>) -> Boolean,
    ): Outcome {
        val wire = ArrayList<Left>()
        val lost = HashSet<Left>()
        var arrivedAt = -1L
        sessionTest {
            val net = testNet()

            fun on(
                host: String,
                port: Int,
            ): NativePeerConnection {
                val way = ImpairedIceNetwork(net, BufferFactory.Default, Impairment { _, _, _, _ -> Fate.After(latencyMillis * MS) })
                way.passes = { end, to, bytes, at ->
                    val left = Left(end.port.toInt(), to.toTransportAddress().port.toInt(), at / MS, bytes)
                    if (left.isData) {
                        val shown =
                            wire.any {
                                it.isAnswer &&
                                    it !in lost &&
                                    it.from == left.to &&
                                    it.to == left.from &&
                                    it.at + latencyMillis <= left.at
                            }
                        assertTrue(shown, "${left.from} sent data to ${left.to} at ${left.at}, which had answered no check")
                    }
                    if (loses(left, wire)) lost += left
                    wire += left
                    left !in lost
                }
                val ends = GatherPlan(listOf(addressOf("10.0.0.$host", port), addressOf("10.0.1.$host", port + 1)))
                return session(backgroundScope, way, IceGatheringPolicy { ends })
            }
            val alice = on("1", A1)
            val bob = on("2", B1)
            backgroundScope.launch { bob.hearAll(alice.localIceCandidates) { true } }
            backgroundScope.launch { alice.hearAll(bob.localIceCandidates) }
            val chat = alice.createDataChannel("chat").orFail()
            launch { chat.send("hello").orFail() }
            alice.offerTo(bob)
            bob.answerTo(alice)
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
            arrivedAt = currentTime
            TwoPeers.connected(alice)
            TwoPeers.connected(bob)
        }
        return Outcome(arrivedAt, wire)
    }

    @Test
    fun theHandshakeBeginsOnTheFirstPairThatAnswered() {
        val outcome = run(latencyMillis = 50) { _, _ -> false }
        assertEquals(400, outcome.arrivedAt)
        assertEquals(1, outcome.handshakeOver.size)
    }

    /** One side's checks of the pair the other side sees first are lost once, so it begins on another one than is nominated. */
    @Test
    fun theNominationFindsAnotherPairWhileTheHandshakeRuns() {
        for (late in listOf(A1, B1)) {
            var moved = 0
            for (latency in 20L..300L step 10) {
                val outcome = run(latency) { it, _ -> it.isRequest && it.from == late && it.to in setOf(A1, B1) && it.at < 400 }
                if (outcome.handshakeOver.size > 1) moved++
                assertTrue(outcome.arrivedAt <= 2_500, "$late, $latency: ${outcome.arrivedAt}")
            }
            assertTrue(moved > 0, "no handshake moved with $late late")
        }
    }

    /** The pair the handshake begins on is never nominated, and nothing at all goes over it from its [after]th datagram on. */
    @Test
    fun theFirstPairDiesBeforeItIsNominated() {
        for (after in 0..8) {
            val arrivals =
                listOf(5L, 50L, 150L).map { latency ->
                    val outcome =
                        run(latency) { it, before ->
                            val first = before.firstOrNull { l -> l.nominates || l.isData } ?: it
                            val data = before.count { l -> l.isData && l.pair == first.pair }
                            it.pair == first.pair && (it.nominates || (it.isData && data >= after) || (data > after))
                        }
                    assertEquals(2, outcome.handshakeOver.size, "$after, $latency")
                    outcome.arrivedAt
                }
            // The other pair is nominated 1.5 seconds after the first one. With eight datagrams the handshake itself is over by then.
            assertEquals(if (after < 8) listOf(3_140L, 3_400L, 3_000L) else listOf(1_550L, 3_500L, 3_300L), arrivals, "$after")
        }
    }

    /** The peer's ClientHello is there while every answer to our own checks is still lost: it is read, and ours waits. */
    @Test
    fun aPeerThatBeginsBeforeWeHaveAPairIsAnsweredWhenWeHaveOne() {
        val outcome = run(latencyMillis = 50) { it, _ -> it.isAnswer && it.to in setOf(A1, A1 + 1) && it.at < 700 }
        val hello = outcome.wire.first { it.isData }
        val answer = outcome.wire.first { it.isData && it.from in setOf(A1, A1 + 1) }
        val shown = outcome.wire.first { it.isAnswer && it.to in setOf(A1, A1 + 1) && it.at >= 700 }
        assertTrue(hello.from in setOf(B1, B1 + 1) && hello.at < 300, "${hello.from} at ${hello.at}")
        assertEquals(shown.at + 50, answer.at)
    }

    /** The peer sends over a pair it never settles on, and leaves. It was connected all the same, on both sides, and before a channel was open. */
    @Test
    fun aConnectionThatIsNeverNominatedIsConnected() =
        sessionTest {
            val net = testNet()

            fun on(
                ip: String,
                port: Int,
            ): NativePeerConnection {
                val way = ImpairedIceNetwork(net, BufferFactory.Default, Impairment { _, _, _, _ -> Fate.After(50 * MS) })
                way.passes = { end, to, bytes, at ->
                    !Left(end.port.toInt(), to.toTransportAddress().port.toInt(), at / MS, bytes).nominates
                }
                return session(backgroundScope, way, GenerationalGathering(ip, port))
            }
            val alice = on(ALICE, A1)
            val bob = on(BOB, B1)
            val states =
                listOf(alice, bob).map { pc ->
                    ArrayList<PeerConnectionState>().also { into ->
                        backgroundScope.launch {
                            pc.connectionState.collect {
                                into +=
                                    it
                            }
                        }
                    }
                }
            backgroundScope.launch { bob.hearAll(alice.localIceCandidates) }
            backgroundScope.launch { alice.hearAll(bob.localIceCandidates) }
            val chat = alice.createDataChannel("chat").orFail()
            val upAt = ArrayList<Long>()
            for (pc in listOf(alice, bob)) {
                backgroundScope.launch {
                    pc.awaitConnected().orFail()
                    upAt += currentTime
                }
            }
            alice.offerTo(bob)
            bob.answerTo(alice)
            chat.openId()
            assertEquals(2, upAt.size)
            assertTrue(upAt.all { it < currentTime }, "connected at $upAt, open at $currentTime")
            chat.send("hello").orFail()
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
            alice.close()
            bob.connectionState.first { it is PeerConnectionState.Closed }
            assertEquals(listOf("Connecting", "Connected", "Closed(by=Here)"), named(states[0]))
            assertEquals(listOf("Connecting", "Connected", "Closed(by=Peer)"), named(states[1]))
        }

    private fun named(states: List<PeerConnectionState>) =
        states.filter { it != PeerConnectionState.New }.map { if (it is PeerConnectionState.Connected) "Connected" else "$it" }

    private companion object {
        const val MS = 1_000_000L
        const val A1 = 4000
        const val B1 = 5000
    }
}

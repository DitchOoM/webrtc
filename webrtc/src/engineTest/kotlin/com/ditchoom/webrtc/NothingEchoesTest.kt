package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedIceNetwork
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Two whole sessions, with every layer answering what arrives, on a network that duplicates, reorders, loses, and is silent for a while. What they send for a
 * message has a bound, and when there is nothing to say they send only what keeps the path.
 *
 * What each guard catches, measured by putting the fault in:
 * - a check that is answered by a check: here and in webrtc-ice.
 * - both sides repeat their flight: in webrtc-dtls only. Nothing comes twice here.
 * - an acknowledgement that is acknowledged, a chunk that is sent again without end: in webrtc-sctp only.
 * - a refusal of the system that brings the next datagram: here only.
 * - every report of a missing chunk counts: in no guard of this name, but in FastRetransmitTest of webrtc-sctp.
 */
class NothingEchoesTest {
    @Test
    fun messagesOnBothSidesWithASilenceInTheMiddle() =
        runTest {
            for (seed in 1..4) {
                val random = Random(seed)
                val under = testNet()
                var silent = false
                val net =
                    ImpairedIceNetwork(
                        under,
                        BufferFactory.Default,
                        Impairment { number, _, _, _ ->
                            check(number < MOST) { "$number datagrams, and no end" }
                            val late = random.nextLong(5, 60) * MS
                            when {
                                silent || random.nextInt(100) < 5 -> Fate.Lost
                                random.nextInt(4) < seed -> Fate.Twice(late, random.nextLong(5, 60) * MS)
                                else -> Fate.After(late)
                            }
                        },
                    )
                val alice = NativePeerConnection(backgroundScope, net, hostAt(ALICE, 4000 + seed))
                val bob = NativePeerConnection(backgroundScope, net, hostAt(BOB, 5000 + seed))
                val peers = TwoPeers(backgroundScope, under, alice, bob)
                val channel = peers.connect()
                var echoed = 0
                backgroundScope.launch { channel.receiveEach { echoed++ } }
                repeat(MESSAGES) {
                    silent = it in 50..130
                    channel.send("message $it")
                    delay(50)
                }
                delay(60_000)
                assertEquals(MESSAGES, echoed)
                val quiet = net.sent
                delay(60_000)
                assertTrue(net.sent - quiet <= MOST_IN_A_QUIET_MINUTE, "seed $seed: ${net.sent - quiet} in a minute without a message")
                alice.close()
                bob.close()
            }
        }

    /** What the system refuses says so at once, and that must not bring the next datagram at once. */
    @Test
    fun whatTheSystemRefusesIsNotSentAgainAtOnce() =
        runTest {
            val net = testNet()
            val peers = TwoPeers(backgroundScope, net)
            peers.connect()
            val passes = HashMap<Pair<TransportAddress, Long>, Int>()
            net.strands = { from ->
                passes[from to currentTime] = (passes[from to currentTime] ?: 0) + 1
                true
            }
            testScheduler.advanceTimeBy(20.seconds)
            // A consent check, and what the layers above had to say at the same time.
            assertTrue(passes.values.all { it <= 2 }, "$passes")
            // Half a second at least between two checks (the initial RTO of RFC 8445 section 14.3), and both sides went on trying.
            assertTrue(passes.size in 10..2 * 2 * 20 + 20, "${passes.size} times something was refused")
        }

    private companion object {
        const val MESSAGES = 200

        /** Each message and its echo once and, where it was lost, once more, with an acknowledgement each time, and what it takes to connect and to stay so. */
        const val MOST = MESSAGES * 2 * 4 + 200

        /** Consent of both sides, at least four seconds apart (RFC 7675 section 5.1), and an answer to each copy. */
        const val MOST_IN_A_QUIET_MINUTE = 32 * 3
    }
}

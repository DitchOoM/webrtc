package com.ditchoom.webrtc

import com.ditchoom.datagramsim.translateOneWay
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A connection that has lost its way to the peer: what it is meanwhile, how it comes back, and when it is over. */
class LostPathTest {
    private val expired = PeerConnectionFailureReason.Ice(IceFailureReason.ConsentExpired)

    private fun TestScope.peers(config: PeerConnectionConfig = PeerConnectionConfig.Default): TwoPeers {
        val net = testNet()
        return TwoPeers(
            backgroundScope,
            net,
            session(backgroundScope, net, GenerationalGathering(ALICE, 4000), config = config),
            session(backgroundScope, net, GenerationalGathering(BOB, 5000), config = config),
        )
    }

    private fun TwoPeers.cut() {
        net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
    }

    private suspend fun PeerConnection.lost() = connectionState.first { it is PeerConnectionState.Lost } as PeerConnectionState.Lost

    @Test
    fun aLostPathIsNoEndUntilThePatienceIsOver() =
        sessionTest {
            val p = peers()
            val chat = p.connect()
            val receiving = async { chat.receiveEach { } }
            p.cut()
            assertEquals(expired, p.alice.lost().why)
            val lostAt = currentTime
            assertIs<DataChannelState.Open>(chat.state.value)
            assertTrue(receiving.isActive)
            assertIs<PathLost>(failureOf { chat.send("into nothing") })

            val end = receiving.await()
            assertEquals(120_000, currentTime - lostAt)
            assertEquals<ChannelEnd>(ChannelEnd.Failed(expired), end)
            assertEquals<PeerConnectionState>(PeerConnectionState.Failed(expired), p.alice.connectionState.value)
            assertTrue(
                p.alice.incomingDataChannels
                    .receiveCatching()
                    .isClosed,
            )
            assertEquals<Negotiation>(Negotiation.Closed, p.alice.negotiation.value)
        }

    /** Nobody closes it: the server's own code is waiting for a channel. */
    @Test
    fun everySocketIsGivenBackWithoutAClose() =
        sessionTest {
            val p = peers()
            p.connect()
            p.cut()
            for (pc in listOf(p.alice, p.bob)) pc.connectionState.first { it is PeerConnectionState.Failed }
            testScheduler.advanceTimeBy(1.seconds)
            assertEquals(emptySet(), p.net.openEnds)
        }

    @Test
    fun aConnectionThatNeverCameUpEndsAsWell() =
        sessionTest {
            val p = peers(PeerConnectionConfig.Default.withLostPathPatience(5.seconds))
            p.cut()
            val chat = p.alice.createDataChannel("never").orFail()
            launch { p.negotiate() }
            val lost = p.alice.lost()
            val lostAt = currentTime
            assertEquals<ChannelEnd>(ChannelEnd.Failed(lost.why), chat.receiveEach { })
            assertEquals(5_000, currentTime - lostAt)
            assertTrue(assertIs<Ended>(failureOf { p.alice.awaitConnected() }).isLostPath())
        }

    @Test
    fun theTimeIsTheApplications() =
        sessionTest {
            val tunnel = peers(PeerConnectionConfig.Default.withLostPathPatience(5.minutes))
            tunnel.connect()
            tunnel.cut()
            tunnel.alice.lost()
            val lostAt = currentTime
            tunnel.alice.connectionState.first { it is PeerConnectionState.Failed }
            assertEquals(300_000, currentTime - lostAt)

            val server = peers(PeerConnectionConfig.Default.withLostPathPatience(Duration.ZERO))
            server.connect()
            server.cut()
            val cutAt = currentTime
            server.alice.connectionState.first { it is PeerConnectionState.Failed }
            assertTrue(currentTime - cutAt <= 36_000, "no longer than consent takes")

            val p = peers(PeerConnectionConfig.Default.withLostPathPatience(Duration.INFINITE))
            p.connect()
            p.cut()
            p.alice.lost()
            testScheduler.advanceTimeBy(1_000.minutes)
            assertIs<PeerConnectionState.Lost>(p.alice.connectionState.value)
        }

    /** Each attempt has the whole time, or the last one before the end would have none. */
    @Test
    fun aRestartStartsTheTimeAgain() =
        sessionTest {
            val p = peers()
            p.connect()
            p.cut()
            p.alice.lost()
            testScheduler.advanceTimeBy(25.seconds)
            p.alice.restartIce()
            p.alice.setLocalDescription().orFail() // and its answer never comes
            val askedAt = currentTime
            p.alice.connectionState.first { it is PeerConnectionState.Failed }
            assertEquals(120_000, currentTime - askedAt)
        }

    /** An application whose signalling is slow or gone offers again and again, by itself or as a policy asks it. */
    @Test
    fun offersThatNobodyAnswersDoNotRenewTheTime() =
        sessionTest {
            for (takesBack in listOf(false, true)) {
                val p = peers()
                p.connect()
                p.cut()
                p.alice.lost()
                testScheduler.advanceTimeBy(25.seconds)
                val askedAt = currentTime
                backgroundScope.launch {
                    while (p.alice.connectionState.value !is PeerConnectionState.Failed) {
                        p.alice.restartIce()
                        p.alice.setLocalDescription().orFail()
                        delay(7.seconds)
                        if (takesBack && p.alice.connectionState.value !is PeerConnectionState.Failed) p.alice.rollback().orFail()
                    }
                }
                p.alice.connectionState.first { it is PeerConnectionState.Failed }
                assertEquals(120_000, currentTime - askedAt, "takes back: $takesBack")
            }
        }

    /** The peer has answered and no pair works: that restart is over, and the next one has its own time. */
    @Test
    fun aRestartThatWasAnsweredIsFollowedByOneWithAllOfTheTime() =
        sessionTest {
            val p = peers()
            p.connect()
            p.cut()
            p.alice.lost()
            p.alice.restartIce()
            p.negotiate()
            p.alice.lost()
            testScheduler.advanceTimeBy(25.seconds)
            p.alice.restartIce()
            p.alice.setLocalDescription().orFail()
            val askedAt = currentTime
            p.alice.connectionState.first { it is PeerConnectionState.Failed }
            assertEquals(120_000, currentTime - askedAt)
        }

    private fun TestScope.askingPeers(): TwoPeers = peers(PeerConnectionConfig.Default.withIceRestartPolicy(IceRestartPolicy.OnLostPath))

    @Test
    fun aPolicyAsksForARestartOncePerLoss() =
        sessionTest {
            val p = askingPeers()
            val chat = p.connect()
            val asked = ArrayList<Set<NegotiationNeed.Reason>>()
            backgroundScope.launch { p.alice.negotiationNeeded.collect { if (it is NegotiationNeed.Needed) asked += it.reasons } }
            p.cut()
            p.alice.lost()
            testScheduler.runCurrent()
            assertEquals(listOf(setOf(NegotiationNeed.Reason.IceRestart)), asked)
            testScheduler.advanceTimeBy(10.seconds)
            assertEquals(1, asked.size)

            p.net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
            p.negotiate()
            p.alice.awaitConnected().orFail()
            chat.send("back").orFail()
            assertEquals("back", chat.nextText())

            p.cut()
            p.alice.lost()
            testScheduler.runCurrent()
            assertEquals(2, asked.size)
        }

    @Test
    fun withoutAPolicyNobodyIsAsked() =
        sessionTest {
            val p = peers()
            p.connect()
            p.cut()
            p.alice.lost()
            testScheduler.runCurrent()
            assertEquals<NegotiationNeed>(NegotiationNeed.NotNeeded, p.alice.negotiationNeeded.value)
        }

    /**
     * A translator begins in the middle of the session, on both ways: every check still arrives and is answered, and no answer comes back. Data
     * goes on until consent has expired (RFC 7675), and a restart finds the pair that works, with the channel still open.
     */
    @Test
    fun answersThatDoNotComeBackLoseThePathAndARestartFindsAnother() =
        sessionTest {
            val net = testNet()

            fun plan(last: Int): IceGatheringPolicy {
                var port = 4000
                return IceGatheringPolicy { GatherPlan(listOf(addressOf("10.0.0.$last", ++port), addressOf("10.0.1.$last", port))) }
            }
            val alice = session(backgroundScope, net, plan(1))
            val bob = session(backgroundScope, net, plan(2))
            val p = TwoPeers(backgroundScope, net, alice, bob)
            val chat = p.connect()
            val pair = assertIs<SelectedPath.Known>(alice.awaitConnected().orFail().path).pair
            net.net.translateOneWay(pair.local.address.toPeerKey(), addressOf("10.0.9.1", 9001).toPeerKey())
            net.net.translateOneWay(pair.remote.address.toPeerKey(), addressOf("10.0.9.2", 9002).toPeerKey())
            chat.send("still carried").orFail()
            assertEquals("still carried", chat.nextText())
            assertEquals(expired, alice.lost().why)
            alice.restartIce()
            p.negotiate()
            alice.awaitConnected().orFail()
            chat.send("on another pair").orFail()
            assertEquals("on another pair", chat.nextText())
        }
}

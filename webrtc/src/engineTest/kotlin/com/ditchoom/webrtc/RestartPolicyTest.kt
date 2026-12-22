package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkMonitor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A phone whose network goes away and comes back: when it asks for restarts, and how many. The signalling always works here. */
class RestartPolicyTest {
    private class Phone(
        private val test: TestScope,
        policy: (NetworkMonitor) -> IceRestartPolicy,
        patience: Duration = 10.minutes,
    ) {
        private val net = test.testNet()
        private val addresses = MutableStateFlow(listOf(WIFI))
        private var port = 4000
        private val monitor =
            object : NetworkMonitor {
                override fun interfaces() = addresses.value.map(::named)

                override val changes: Flow<List<LocalInterface>> get() = addresses.map { it.map(::named) }
            }

        private fun named(ip: String) = LocalInterface(NetworkId(ip), addressOf(ip, 0))

        val peers =
            TwoPeers(
                test.backgroundScope,
                net,
                NativePeerConnection(
                    test.backgroundScope,
                    net,
                    IceGatheringPolicy { GatherPlan(addresses.value.filter { it != LOOPBACK }.map { addressOf(it, port++) }) },
                    config = PeerConnectionConfig.Default.withIceRestartPolicy(policy(monitor)).withLostPathPatience(patience),
                ),
                NativePeerConnection(
                    test.backgroundScope,
                    net,
                    GenerationalGathering(BOB, 5000),
                    config = PeerConnectionConfig.Default.withLostPathPatience(10.minutes),
                ),
            )

        /** When a restart was asked for, in milliseconds after [clear]. */
        val asked = ArrayList<Long>()
        var since = 0L
            private set

        fun clear() {
            asked.clear()
            since = test.currentTime
        }

        /** Connects, and from then on makes the offer whenever one is needed, as an application does. */
        suspend fun connect() {
            peers.connect()
            test.backgroundScope.launch {
                peers.alice.negotiationNeeded.collect {
                    if (it is NegotiationNeed.Needed) {
                        asked += test.currentTime - since
                        peers.negotiate()
                    }
                }
            }
            test.testScheduler.runCurrent()
        }

        fun cut() {
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
        }

        fun has(vararg ips: String) {
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> ips.none { it != LOOPBACK } }
            addresses.value = ips.toList()
        }
    }

    private fun TestScope.passes(time: Duration) {
        testScheduler.advanceTimeBy(time)
        testScheduler.runCurrent()
    }

    /** On the phone this asked 2,670 times in 27 seconds. */
    @Test
    fun withoutANetworkItAsksLessAndLess() =
        runTest {
            val phone = Phone(this, { IceRestartPolicy.OnLostPath })
            phone.connect()
            phone.has(LOOPBACK)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Lost }
            phone.clear()
            passes(90.seconds)
            val pauses = phone.asked.zipWithNext { a, b -> b - a }
            assertEquals(0, phone.asked.first())
            val wanted = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L)
            assertEquals(wanted.size, pauses.size, "$pauses")
            for ((pause, least) in pauses.zip(wanted)) assertTrue(pause in least..least * 12 / 10, "$pauses")

            phone.has(MOBILE)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Connected }
            val took = currentTimeSince(phone) - phone.asked.last()
            assertTrue(took < 1_000, "asked at ${phone.asked.last()}, and it took $took")
        }

    @Test
    fun withAMonitorItWaitsForAnAddressAndAsksAtOnce() =
        runTest {
            for (away in listOf(20.seconds, 50.seconds, 5.minutes)) {
                val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
                phone.connect()
                phone.clear()
                phone.has(LOOPBACK)
                passes(1.seconds)
                assertEquals(emptyList(), phone.asked, "there is nothing to go on from")
                passes(away - 1.seconds)
                phone.clear()
                phone.has(MOBILE)
                testScheduler.runCurrent()
                assertEquals(listOf(0L), phone.asked, "after $away")
                phone.peers.alice.connectionState
                    .first { it is PeerConnectionState.Connected }
                assertTrue(currentTimeSince(phone) < 1_000, "after $away")
            }
        }

    private fun TestScope.currentTimeSince(phone: Phone): Long = currentTime - phone.since

    /** After restarts that found nothing, the one that does is nominated like any other. */
    @Test
    fun afterAnyNumberOfFailuresTheNextRestartConnectsAtOnce() =
        runTest {
            for (failures in 1..6) {
                val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
                phone.connect()
                phone.has(LOOPBACK)
                phone.peers.alice.connectionState
                    .first { it is PeerConnectionState.Lost }
                phone.clear()
                while (phone.asked.size < failures) passes(100.milliseconds)
                phone.clear()
                phone.has(MOBILE)
                phone.peers.alice.connectionState
                    .first { it is PeerConnectionState.Connected }
                assertTrue(currentTimeSince(phone) < 1_000, "after $failures failures it took ${currentTimeSince(phone)} ms")
            }
        }

    /** The new address goes again while the restart that uses it is under way, and a third one comes. */
    @Test
    fun aRestartWhoseAddressIsGoneIsFollowedByAnother() =
        runTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            phone.has(LOOPBACK, "10.0.0.7")
            // Nothing arrives there.
            phone.cut()
            passes(2.seconds)
            assertEquals(listOf(0L), phone.asked)
            phone.has(MOBILE)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Connected }
            assertEquals(listOf(0L, 2_000L), phone.asked)
        }

    /** An interface that comes and goes all the time does not get an offer each time. */
    @Test
    fun twoRequestsAreNeverCloserThanTheFloor() =
        runTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            repeat(100) {
                phone.has(if (it % 2 == 0) MOBILE else WIFI)
                passes(20.milliseconds)
            }
            val pauses = phone.asked.zipWithNext { a, b -> b - a }
            assertTrue(phone.asked.size in 2..5 && pauses.all { it >= 500 }, "${phone.asked}")
        }

    /** The connection ends when its patience does: asking does not keep it alive for ever. */
    @Test
    fun theLastAttemptIsTheEnd() =
        runTest {
            val phone = Phone(this, { IceRestartPolicy.OnLostPath }, patience = 30.seconds)
            phone.connect()
            phone.has(LOOPBACK)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Lost }
            phone.clear()
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Failed }
            assertTrue(phone.asked.last() < 30_000)
            assertEquals(phone.asked.last() + 30_000, currentTimeSince(phone))
        }

    private companion object {
        const val WIFI = ALICE
        const val MOBILE = "10.0.0.9"
        const val LOOPBACK = "127.0.0.1"
    }
}

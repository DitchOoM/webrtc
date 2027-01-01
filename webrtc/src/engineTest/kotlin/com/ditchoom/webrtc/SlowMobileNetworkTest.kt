package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.NatProfile
import com.ditchoom.datagramsim.NatSite
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.stun.StunServerMachine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A phone on a mobile network that is slow, or carries nothing for a while, and a peer at home, each behind a router that lets in only whom it was sent to.
 * There is no relay: they meet only when the peer has been told the phone's address outside, which a STUN server says. Virtual time.
 */
class SlowMobileNetworkTest {
    /** Both, and what is said between them, which takes as long as anything else on this network. */
    private class Meeting(
        private val test: TestScope,
        roundTrip: Duration,
        deadFor: Duration = Duration.ZERO,
    ) {
        private val factory = BufferFactory.Default
        private val way = roundTrip / 2
        private val net = VirtualIceNetwork(factory) { test.testScheduler.currentTime * 1_000_000 }

        init {
            net.net.latencyNanos = way.inWholeNanoseconds
            for (server in SERVERS) net.serve(test.backgroundScope, StunServerMachine(), factory, addressOf(server, 3478))
            val back = test.currentTime + deadFor.inWholeMilliseconds
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> test.currentTime < back }
        }

        private fun behind(
            outside: String,
            inside: List<String>,
            port: Int,
        ): NativePeerConnection {
            val site: IceNetwork = NatSite(net, addressOf(outside, 0).ip, NatProfile.PortRestrictedCone, factory)
            var next = port
            return session(
                test.backgroundScope,
                site,
                IceGatheringPolicy { GatherPlan(inside.map { addressOf(it, next++) }, SERVERS.map { addressOf(it, 3478) }) },
            )
        }

        val phone = behind("203.0.113.10", listOf("10.0.0.2", "10.0.0.3"), 5000)
        val home = behind("203.0.113.20", listOf("10.0.1.2", "10.0.1.3"), 6000)

        /** What the phone's application sees. */
        val seen = ArrayList<PeerConnectionState>()

        /** One number a second goes from the phone to the peer: when each went, and which arrived when. */
        val sentAt = ArrayList<Long>()
        val got = ArrayList<Pair<Int, Long>>()

        /** The network carries for a minute: every number that went out in it has arrived [patience] later, in order, and nothing was lost meanwhile. */
        suspend fun carriesForAMinute(patience: Duration) {
            val since = test.currentTime
            delay(60.seconds + patience)
            val due = sentAt.count { it <= since + 60_000 }
            assertTrue(due >= 60, "$due numbers went out")
            assertTrue(got.size >= due, "$due went out until then, ${got.size} arrived: $seen, home ${home.connectionState.value}")
            assertEquals(got.indices.toList(), got.map { it.first })
            assertEquals(0, seen.count { it is PeerConnectionState.Lost }, "$seen")
        }

        suspend fun begins() {
            test.backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { phone.connectionState.collect { seen += it } }
            for ((from, to) in listOf(phone to home, home to phone)) {
                test.backgroundScope.launch {
                    for (candidate in from.localIceCandidates) {
                        launch {
                            delay(way)
                            to.addIceCandidate(candidate).orFail()
                        }
                    }
                }
            }
            val channel = phone.createDataChannel("p2p").orFail()
            test.backgroundScope.launch {
                home.incomingDataChannels.receive().receiveEach { got += (it as ReceivedMessage.Text).text.toInt() to test.currentTime }
            }
            test.backgroundScope.launch {
                channel.openId()
                var number = 0
                while (true) {
                    // The test is over, or the connection is, which [carriesForAMinute] sees.
                    channel.send("${number++}").getOrElse { return@launch }
                    sentAt += test.currentTime
                    delay(1.seconds)
                }
            }
            exchange()
        }

        suspend fun exchange() {
            val offer = phone.setLocalDescription().orFail()
            delay(way)
            home.setRemoteDescription(offer).orFail()
            val answer = home.setLocalDescription().orFail()
            delay(way)
            phone.setRemoteDescription(answer).orFail()
        }

        /** Both connected within [limit]; how long it took from now. */
        suspend fun connected(limit: Duration): Long? {
            val from = test.currentTime
            val are =
                withTimeoutOrNull(limit) {
                    for (side in listOf(phone, home)) side.connectionState.first { it is PeerConnectionState.Connected }
                }
            return if (are == null) null else test.currentTime - from
        }
    }

    @Test
    fun whereEveryAnswerTakesNineSecondsTheyConnect() {
        for (roundTrip in listOf(3.seconds, 9.seconds)) {
            sessionTest {
                val meeting = Meeting(this, roundTrip)
                meeting.begins()
                val took = meeting.connected(120.seconds)
                assertTrue(took != null, "$roundTrip: ${meeting.seen}, home ${meeting.home.connectionState.value}")
                assertEquals(1, meeting.seen.count { it is PeerConnectionState.Connecting }, "$roundTrip: ${meeting.seen}")
                assertEquals(0, meeting.seen.count { it is PeerConnectionState.Lost }, "$roundTrip: ${meeting.seen}")
                delay(roundTrip * 6) // the handshakes of DTLS and SCTP and of the channel
                meeting.carriesForAMinute(patience = roundTrip * 3)
            }
        }
    }

    /** Dead for as long, and back with nobody saying so: STUN's question and the checks go out at most four seconds later. */
    @Test
    fun aNetworkThatIsBackAfterTwentySecondsConnectsThemAndNothingWasLostMeanwhile() {
        for (deadFor in listOf(5.seconds, 10.seconds, 16.seconds, 20.seconds, 30.seconds)) {
            sessionTest {
                val meeting = Meeting(this, 100.milliseconds, deadFor)
                meeting.begins()
                val took = meeting.connected(120.seconds)
                assertTrue(took != null && took <= (deadFor + 9.seconds).inWholeMilliseconds, "$deadFor: $took, ${meeting.seen}")
                assertEquals(0, meeting.seen.count { it is PeerConnectionState.Lost }, "$deadFor: ${meeting.seen}")
                delay(5.seconds)
                meeting.carriesForAMinute(patience = 5.seconds)
            }
        }
    }

    /**
     * An hour in which the signalling works and nothing else does, and no end to the application's patience: what that costs is bounded, and does not grow.
     */
    @Test
    fun anHourWithoutAPathCostsABoundedNumberOfChecks() =
        sessionTest {
            var datagrams = 0
            val world =
                RoamWorld(this, stun = listOf(addressOf("203.0.113.2", 3478), addressOf("203.0.113.3", 3478)), patience = Duration.INFINITE)
            world.phone.addresses.value = listOf(MOBILE, "10.0.1.2", "10.0.1.3")
            world.begins()
            world.net.net.dropRule =
                VirtualDatagramNet.DropRule { from, _, _ ->
                    if (isPhones(from.ipv4)) datagrams++
                    true
                }
            delay(1.hours)
            val aMinute = datagrams / 60
            println("an hour without a path: $datagrams datagrams, $aMinute a minute, ${world.phone.asked.size} restarts")
            assertTrue(aMinute in 1..MOST_A_MINUTE, "$aMinute a minute")
            assertTrue(world.phone.asked.size in 40..90, "${world.phone.asked.size} restarts")
        }

    private fun isPhones(address: UInt) = address shr 8 == 0x0A0001u

    private companion object {
        val SERVERS = listOf("203.0.113.2", "203.0.113.3")
        const val MOST_A_MINUTE = 100
    }
}

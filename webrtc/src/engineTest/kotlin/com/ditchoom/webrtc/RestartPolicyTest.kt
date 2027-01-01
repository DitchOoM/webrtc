package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.ReconnectDecide
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.after
import com.ditchoom.webrtc.ice.CandidatePair
import com.ditchoom.webrtc.ice.DefaultNetwork
import com.ditchoom.webrtc.ice.DefaultNetworks
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkImprovements
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.SecondRoute
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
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
        second: SecondRoute = SecondRoute.Ready,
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
                session(
                    test.backgroundScope,
                    net,
                    IceGatheringPolicy {
                        GatherPlan(
                            addresses.value.filter { it != LOOPBACK && it != LEFT_OUT }.map { addressOf(it, port++) },
                        )
                    },
                    config =
                        PeerConnectionConfig.Default
                            .withIceRestartPolicy(
                                policy(monitor),
                            ).withLostPathPatience(patience)
                            .withSecondRoute(second),
                ),
                session(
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
        suspend fun connect(): DataChannel = peers.connect().also { offersWhenNeeded() }

        suspend fun offersWhenNeeded() {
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

        /** It has [ips], and only from [works] anything arrives or is heard. The system knows no way from [stranded], and says so. */
        fun hasButOnly(
            works: String,
            vararg ips: String,
            stranded: String = LOOPBACK,
        ) {
            val dead = (ips.toList() - works).map { addressOf(it, 0).ip }
            net.strands = { it.ip == addressOf(stranded, 0).ip }
            net.net.dropRule =
                VirtualDatagramNet.DropRule { from, to, _ -> from.toTransportAddress().ip in dead || to.toTransportAddress().ip in dead }
            addresses.value = ips.toList()
        }

        /** Nothing it sends arrives. */
        fun isNotHeard() {
            net.net.dropRule = VirtualDatagramNet.DropRule { from, _, _ -> from.toTransportAddress().ip == addressOf(WIFI, 0).ip }
        }

        fun has(vararg ips: String) {
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> ips.none { it != LOOPBACK } }
            addresses.value = ips.toList()
        }
    }

    /** It has mobile beside its Wi-Fi, and the peer has been told. */
    private suspend fun Phone.knowsBoth() {
        hasButOnly(works = WIFI, WIFI, MOBILE)
        delay(20.seconds)
        assertEquals(1, asked.size)
        clear()
    }

    private fun TestScope.passes(time: Duration) {
        testScheduler.advanceTimeBy(time)
        testScheduler.runCurrent()
    }

    /** On the phone this asked 2,670 times in 27 seconds. */
    @Test
    fun withoutANetworkItAsksLessAndLess() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnLostPath })
            phone.connect()
            phone.has(LOOPBACK)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Lost }
            phone.clear()
            passes(90.seconds)
            assertEquals(0, phone.asked.first())
            assertTrue(phone.asked.size in 9..12, "${phone.asked}")
            assertWaitsGrow(phone.asked, slack = 50)

            phone.has(MOBILE)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Connected }
            val took = currentTimeSince(phone) - phone.asked.last()
            assertTrue(took < 1_000, "asked at ${phone.asked.last()}, and it took $took")
        }

    @Test
    fun withAMonitorItWaitsForAnAddressAndAsksAtOnce() =
        sessionTest {
            for (away in listOf(20.seconds, 50.seconds, 5.minutes)) {
                val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
                phone.connect()
                phone.clear()
                phone.has(LOOPBACK)
                passes(1.seconds)
                assertEquals(emptyList(), phone.asked, "there is nothing to go on from")
                passes(away - 1.seconds)
                val left = untilItMayAsk(phone)
                phone.clear()
                phone.has(MOBILE)
                passes(left.milliseconds)
                assertEquals(listOf(left), phone.asked, "after $away")
                phone.peers.alice.connectionState
                    .first { it is PeerConnectionState.Connected }
                assertTrue(currentTimeSince(phone) < 1_000, "after $away")
            }
        }

    private class Policy(
        test: TestScope,
        first: PeerConnectionState = PeerConnectionState.Restarting(PATH),
    ) {
        val state = MutableStateFlow(first)
        val asked = ArrayList<Long>()
        var holds = true
        val policy =
            RestartPolicy(
                states = state,
                patience = 10.minutes,
                now = { Nanos(test.currentTime * 1_000_000) },
                holds = { holds },
                ask = { asked += test.currentTime },
            )

        init {
            test.backgroundScope.launch { policy.run() }
        }

        fun told(vararg ips: String) = policy.restartWouldHelp(RestartReason.Addresses(ips.mapTo(HashSet()) { addressOf(it, 0).ip }))
    }

    /**
     * The waits after the first of [asked] are those of every session that dials again: from half to all of 250 ms, which doubles each time up to 30 s, and
     * never closer than two requests may be. What is told once a second comes up to that much later: [slack].
     */
    private fun assertWaitsGrow(
        asked: List<Long>,
        slack: Long = 1_000,
    ) {
        for ((number, wait) in asked.zipWithNext { a, b -> b - a }.withIndex()) {
            val full = minOf(30_000L, 250L shl number)
            assertTrue(wait in maxOf(500, full / 2)..maxOf(500, full) + slack, "wait $number is $wait of $full: $asked")
        }
    }

    /** The patience counts from the loss and over every attempt since, or a path that never comes back would be asked for without end. */
    @Test
    fun aPathThatStaysLostIsAskedForNoLongerThanThePatience() =
        sessionTest {
            val lost = PeerConnectionState.Lost(PeerConnectionFailureReason.Ice(IceFailureReason.ConsentExpired))
            val phone = Policy(this, first = lost)
            var seen = 0
            repeat(20 * 60) {
                delay(1.seconds)
                if (phone.asked.size == seen) return@repeat
                seen = phone.asked.size
                phone.state.value = PeerConnectionState.Connecting
                delay(39.seconds)
                phone.state.value = lost
            }
            assertTrue(phone.asked.size >= 8, "${phone.asked}")
            assertTrue(phone.asked.last() in 9.minutes.inWholeMilliseconds..10.minutes.inWholeMilliseconds, "${phone.asked}")
        }

    /** A silent pair has the addresses read once a second, and none of them is one the restart stands on: the same reason each time. */
    @Test
    fun theSameReasonIsAskedForLessAndLess() =
        sessionTest {
            val phone = Policy(this)
            repeat(70) {
                phone.told(MOBILE)
                delay(1.seconds)
            }
            assertEquals(0, phone.asked.first())
            assertTrue(phone.asked.size in 7..10, "${phone.asked}")
            assertWaitsGrow(phone.asked)
        }

    /** Another address comes in the middle of a pause of eight seconds: it is asked for at once, and the pauses begin again. */
    @Test
    fun aNewReasonIsAskedForAtOnceAndThePausesBeginAgain() =
        sessionTest {
            val phone = Policy(this)
            repeat(20) {
                if (it < 9) phone.told(MOBILE) else phone.told(MOBILE, OPERATORS)
                delay(1.seconds)
            }
            val (before, after) = phone.asked.partition { it < 9_000 }
            assertWaitsGrow(before)
            assertEquals(9_000, after.first())
            assertWaitsGrow(after)
            assertTrue(after.size >= 4, "$after")
        }

    /** Two networks take turns and neither gives a path: each is new once, and the pauses grow over both. */
    @Test
    fun twoNetworksInTurnAreAskedForLessAndLess() =
        sessionTest {
            val phone = Policy(this)
            repeat(70) {
                phone.told(if (it % 2 == 0) MOBILE else OPERATORS)
                delay(1.seconds)
            }
            assertEquals(listOf(0L, 1_000L), phone.asked.take(2))
            assertTrue(phone.asked.size in 8..11, "${phone.asked}")
            assertWaitsGrow(phone.asked.drop(1))
        }

    /** The third network is new, also after the other two have taken turns. */
    @Test
    fun aThirdNetworkIsAskedForAtOnce() =
        sessionTest {
            val phone = Policy(this)
            repeat(10) {
                phone.told(if (it % 2 == 0) MOBILE else OPERATORS)
                delay(1.seconds)
            }
            assertWaitsGrow(phone.asked.drop(1))
            phone.told(LEFT_OUT)
            delay(1.seconds)
            assertEquals(10_000L, phone.asked.last())
        }

    /** Such a restart is over when its pause is and nothing speaks for another: a loss much later is asked about as soon as the first one. */
    @Test
    fun aRestartThatEndedOnTheSamePathAndHelpedIsNoFailure() =
        sessionTest {
            val phone = Policy(this, PeerConnectionState.Connected(PATH))
            repeat(5) {
                phone.told(MOBILE)
                delay(20.seconds)
            }
            phone.asked.clear()
            val since = currentTime
            phone.state.value = PeerConnectionState.Lost(PeerConnectionFailureReason.Ice(IceFailureReason.ConsentExpired))
            delay(8.seconds)
            assertEquals(since, phone.asked.first())
            assertWaitsGrow(phone.asked, slack = 0)
            assertTrue(phone.asked.size >= 4, "${phone.asked}")
        }

    /** As long as its reason is told again, a restart that ended on the same path did not help. */
    @Test
    fun aRestartThatEndedOnTheSamePathForNothingIsAskedForLessAndLess() =
        sessionTest {
            val phone = Policy(this, PeerConnectionState.Connected(PATH))
            repeat(20) {
                phone.told(MOBILE)
                delay(1.seconds)
            }
            assertEquals(0, phone.asked.first())
            assertTrue(phone.asked.size in 5..7, "${phone.asked}")
            assertWaitsGrow(phone.asked)
        }

    /** After a restart that has brought a pair the same reason is as good as new. */
    @Test
    fun aRestartThatWorkedEndsThePauses() =
        sessionTest {
            val phone = Policy(this, PeerConnectionState.Connected(PATH))
            repeat(4) {
                phone.told(MOBILE)
                delay(1.seconds)
            }
            assertWaitsGrow(phone.asked)
            phone.asked.clear()
            phone.state.value = PeerConnectionState.Connected(OTHER_PATH)
            delay(1.seconds)
            phone.told(MOBILE)
            delay(500)
            phone.told(MOBILE)
            delay(5.seconds)
            assertEquals(listOf(5_000L, 5_500L), phone.asked)
        }

    /** The pair answers again while the pause lasts, so nobody needs the restart any more. */
    @Test
    fun aReasonThatIsOverWhenThePauseIsIsNotAskedFor() =
        sessionTest {
            val phone = Policy(this)
            phone.told(MOBILE)
            delay(200)
            phone.told(MOBILE)
            phone.holds = false
            delay(60.seconds)
            assertEquals(listOf(0L), phone.asked)
        }

    private suspend fun TestScope.toldOf(monitor: NetworkMonitor): List<SessionDiagnostic> {
        val diagnostics = ArrayList<SessionDiagnostic>()
        val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(monitor) })
        backgroundScope.launch {
            phone.peers.alice.diagnostics
                .collect { diagnostics += it }
        }
        phone.connect()
        passes(10.seconds)
        return diagnostics.filter { it is SessionDiagnostic.NetworkMonitorTellsAddressesOnly }
    }

    private open class Deaf : NetworkMonitor {
        override fun interfaces(): List<LocalInterface> = listOf(LocalInterface(NetworkId(WIFI), addressOf(WIFI, 0)))

        override val changes: Flow<List<LocalInterface>> = emptyFlow()
    }

    /** As the system's own. */
    private class Hearing :
        Deaf(),
        NetworkImprovements,
        DefaultNetworks {
        override val improvements: Flow<Unit> = emptyFlow()
        override val defaultNetwork: Flow<DefaultNetwork> = emptyFlow()
    }

    /** An application's monitor that wraps the system's one hides what that hears, and the application is told, once. */
    @Test
    fun aMonitorThatHidesTheDefaultNetworkIsReported() =
        sessionTest {
            val systems = Hearing()
            assertEquals(emptyList(), toldOf(systems))
            val wrapped = object : NetworkMonitor by systems {}
            assertEquals(listOf<SessionDiagnostic>(SessionDiagnostic.NetworkMonitorTellsAddressesOnly), toldOf(wrapped))
        }

    /** What is left of the pause between two requests, whatever they are for. */
    private fun TestScope.untilItMayAsk(phone: Phone): Long =
        phone.asked.lastOrNull()?.let { maxOf(0, it + RestartPolicy.HINT_PACE.inWholeMilliseconds - currentTimeSince(phone)) } ?: 0

    @Test
    fun anAddressRightAfterARequestWaitsForThePauseBetweenTwo() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            phone.has(LOOPBACK)
            while (phone.asked.size < 6) passes(10.milliseconds)
            passes(80.milliseconds)
            val left = untilItMayAsk(phone)
            assertTrue(left in 400..420, "$left")
            phone.clear()
            phone.has(MOBILE)
            passes(1.seconds)
            assertEquals(listOf(left), phone.asked)
        }

    private fun TestScope.currentTimeSince(phone: Phone): Long = currentTime - phone.since

    /** After restarts that found nothing, the one that does is nominated like any other. */
    @Test
    fun afterAnyNumberOfFailuresTheNextRestartConnectsAtOnce() =
        sessionTest {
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
        sessionTest {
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

    /** A phone that leaves Wi-Fi has an address for its operator's services first, and the one that leads to the internet a second later. */
    @Test
    fun anAddressThatComesWhileARestartIsUnderWayIsAskedForAtOnce() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            phone.hasButOnly(works = MOBILE, OPERATORS)
            passes(1.seconds)
            assertEquals(listOf(0L), phone.asked)
            phone.hasButOnly(works = MOBILE, OPERATORS, MOBILE)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Connected }
            assertEquals(listOf(0L, 1_000L), phone.asked)
            assertTrue(currentTimeSince(phone) < 2_000, "it took ${currentTimeSince(phone)} ms")
        }

    /** An address the restart did not take is not news when something else changes. */
    @Test
    fun anAddressTheApplicationLeavesOutIsAskedForOnce() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            phone.hasButOnly(works = MOBILE, OPERATORS, LEFT_OUT)
            repeat(10) {
                passes(2.seconds)
                phone.hasButOnly(works = MOBILE, OPERATORS, LEFT_OUT, *(if (it % 2 == 0) arrayOf(LOOPBACK) else emptyArray()))
            }
            assertEquals(listOf(0L), phone.asked)
        }

    /** The first connection has its own time, and an answer may still be on its way over the signalling. */
    @Test
    fun beforeThereIsAConnectionAnAddressMoreIsNoReasonToBeginAgain() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.cut()
            phone.peers.alice
                .createDataChannel(DataChannelConfig(label = "chat"))
                .orFail()
            phone.peers.negotiate()
            phone.offersWhenNeeded()
            passes(1.seconds)
            phone.clear()
            phone.hasButOnly(works = LOOPBACK, WIFI, MOBILE)
            passes(5.seconds)
            assertEquals(emptyList(), phone.asked)
        }

    /** Back in Wi-Fi: the old address is still listed, and the system has no way from it any more. */
    @Test
    fun anAddressTheSystemHasNoWayFromIsLeftForAnother() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            phone.hasButOnly(works = WIFI, WIFI, MOBILE)
            passes(4.seconds)
            assertEquals(listOf(0L), phone.asked, "the peer is told of another address, and the data stays")
            for ((from, to) in listOf(WIFI to MOBILE, MOBILE to WIFI, WIFI to MOBILE)) {
                phone.clear()
                phone.hasButOnly(works = to, WIFI, MOBILE, stranded = from)
                phone.peers.alice.connectionState
                    .first { it !is PeerConnectionState.Connected }
                phone.peers.alice.connectionState
                    .first { it is PeerConnectionState.Connected }
                assertEquals(1, phone.asked.size, "from $from")
                assertTrue(currentTimeSince(phone) < 10_000, "from $from it took ${currentTimeSince(phone)} ms")
                phone.hasButOnly(works = to, WIFI, MOBILE)
                passes(10.seconds)
            }
        }

    /** As a phone does it that is back in Wi-Fi: the system refuses for a moment, and then takes what is sent and loses it. */
    @Test
    fun anAddressThatWasRefusedOnceAndIsSilentIsLeftForAnother() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            val channel = phone.connect()
            phone.clear()
            phone.hasButOnly(works = WIFI, WIFI, MOBILE)
            passes(4.seconds)
            assertEquals(listOf(0L), phone.asked, "the peer is told of another address, and the data stays")
            phone.clear()
            phone.hasButOnly(works = MOBILE, WIFI, MOBILE, stranded = WIFI)
            channel.send("on its way").orFail()
            passes(400.milliseconds)
            phone.hasButOnly(works = MOBILE, WIFI, MOBILE)
            phone.peers.alice.connectionState
                .first { it !is PeerConnectionState.Connected }
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Connected }
            assertEquals(1, phone.asked.size)
            assertTrue(currentTimeSince(phone) < 5_000, "it took ${currentTimeSince(phone)} ms")
        }

    /** The system refuses nothing, and nothing comes any more. */
    @Test
    fun anAddressThatFallsSilentIsLeftForAnother() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            for ((from, to) in listOf(WIFI to MOBILE, MOBILE to WIFI)) {
                phone.hasButOnly(works = from, WIFI, MOBILE)
                passes(20.seconds)
                phone.clear()
                phone.hasButOnly(works = to, WIFI, MOBILE)
                phone.peers.alice.connectionState
                    .first { it !is PeerConnectionState.Connected }
                phone.peers.alice.connectionState
                    .first { it is PeerConnectionState.Connected }
                assertEquals(1, phone.asked.size, "from $from")
                // The next consent check is at most six seconds away (RFC 7675 section 5.1), and has four to be answered.
                assertTrue(currentTimeSince(phone) < 10_500, "from $from it took ${currentTimeSince(phone)} ms")
            }
        }

    /** Our checks do not arrive, and the peer's messages do: consent decides about that (RFC 7675 section 5.1), and not we, unless a second way is ready. */
    @Test
    fun whileThePeerIsHeardAnUnansweredCheckIsNoReasonToMove() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) }, second = SecondRoute.None)
            phone.connect()
            val fromBob =
                phone.peers.bob
                    .createDataChannel(DataChannelConfig(label = "news"))
                    .orFail()
            fromBob.openId()
            phone.knowsBoth()
            phone.isNotHeard()
            repeat(100) {
                fromBob.send("$it").orFail()
                passes(100.milliseconds)
            }
            assertEquals(emptyList(), phone.asked)
        }

    /** The way is silent for six seconds again and again and nobody answers the offers: that it was well in between, on the same path, is no reason to begin anew. */
    @Test
    fun silencesOfTheSamePathAreAskedForLessAndLess() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) }, second = SecondRoute.None)
            phone.connect()
            phone.knowsBoth()
            repeat(12) {
                phone.hasButOnly(works = MOBILE, WIFI, MOBILE)
                passes(6.seconds)
                phone.hasButOnly(works = WIFI, WIFI, MOBILE)
                passes(3.seconds)
            }
            assertTrue(phone.asked.size <= 6, "${phone.asked}")
        }

    /** A lift or a tunnel, also when it comes with a signal of the network, as here each time. */
    @Test
    fun aShortSilenceIsNoReasonToMove() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.knowsBoth()
            repeat(20) {
                phone.hasButOnly(works = MOBILE, WIFI, MOBILE)
                passes(2_400.milliseconds)
                phone.hasButOnly(works = WIFI, WIFI, MOBILE)
                passes(7.seconds + (it * 130).milliseconds)
            }
            assertEquals(emptyList(), phone.asked)
        }

    /** With nowhere else to go it stays, and goes when there is somewhere. */
    @Test
    fun anAddressTheSystemHasNoWayFromIsKeptWhileItIsTheOnlyOne() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            phone.hasButOnly(works = MOBILE, WIFI, stranded = WIFI)
            passes(20.seconds)
            assertEquals(emptyList(), phone.asked)
            phone.hasButOnly(works = MOBILE, WIFI, MOBILE, stranded = WIFI)
            phone.peers.alice.connectionState
                .first { it !is PeerConnectionState.Connected }
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Connected }
            assertEquals(listOf(20_000L), phone.asked)
            assertTrue(currentTimeSince(phone) < 21_000, "it took ${currentTimeSince(phone)} ms")
        }

    /** The waits are those of the plan it was given, whichever that is. */
    @Test
    fun anotherPlanIsAskedAndNotTheUsualOne() =
        sessionTest {
            val states =
                MutableStateFlow<PeerConnectionState>(
                    PeerConnectionState.Lost(PeerConnectionFailureReason.Ice(IceFailureReason.ConsentExpired)),
                )
            val attempts = ArrayList<Int>()
            val asked = ArrayList<Long>()
            val everySevenSecondsTwice =
                ReconnectDecide { _, attempt, now ->
                    attempts += attempt
                    if (attempt > 2) ReconnectDecision.GiveUp else ReconnectDecision.retryAt(now.after(7.seconds))
                }
            val policy =
                RestartPolicy(
                    states,
                    patience = 1.minutes * 60,
                    now = { Nanos(currentTime * 1_000_000) },
                    decide = everySevenSecondsTwice,
                    ask = { asked += currentTime },
                )
            backgroundScope.launch { policy.run() }
            delay(30.minutes)
            assertEquals(listOf(0L, 7_000L, 14_000L), asked)
            assertEquals(setOf(1, 2, 3), attempts.toSet())
        }

    /** The plan leaves the other address out, so a restart does not help, and is not asked for again and again. */
    @Test
    fun anAddressTheApplicationLeavesOutIsNoWayOut() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            phone.connect()
            phone.clear()
            phone.hasButOnly(works = MOBILE, WIFI, LEFT_OUT, stranded = WIFI)
            passes(20.seconds)
            assertEquals(listOf(0L, 4_000L), phone.asked, "for the address that came, and for the silence")
        }

    /** The system refuses for a moment, the next check is lost, and the one after it arrives. */
    @Test
    fun aCheckThatIsLostAfterARefusalDoesNotDecide() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            val channel = phone.connect()
            phone.knowsBoth()
            phone.hasButOnly(works = WIFI, WIFI, MOBILE, stranded = WIFI)
            channel.send("on its way").orFail()
            passes(300.milliseconds)
            phone.hasButOnly(works = MOBILE, WIFI, MOBILE)
            passes(800.milliseconds)
            phone.hasButOnly(works = WIFI, WIFI, MOBILE)
            passes(20.seconds)
            assertEquals(emptyList(), phone.asked)
        }

    /** A moment without a way is no reason to move. */
    @Test
    fun aMomentWithoutAWayIsNoReasonToMove() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnNetworkChange(it) })
            val channel = phone.connect()
            phone.knowsBoth()
            repeat(5) {
                phone.hasButOnly(works = WIFI, WIFI, MOBILE, stranded = WIFI)
                channel.send("$it").orFail()
                passes(900.milliseconds)
                phone.hasButOnly(works = WIFI, WIFI, MOBILE)
                assertEquals("$it", channel.nextText())
                passes(5.seconds)
            }
            assertEquals(emptyList(), phone.asked)
        }

    /** An interface that comes and goes all the time does not get an offer each time. */
    @Test
    fun twoRequestsAreNeverCloserThanTheFloor() =
        sessionTest {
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
    fun offersThatNobodyAnswersEndWithThePatience() =
        sessionTest {
            val phone = Phone(this, { IceRestartPolicy.OnLostPath }, patience = 30.seconds)
            phone.connect()
            phone.has(LOOPBACK)
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Lost }
            phone.clear()
            phone.peers.alice.connectionState
                .first { it is PeerConnectionState.Failed }
            assertTrue(phone.asked.size > 3 && phone.asked.last() < 30_000, "${phone.asked}")
            assertEquals(phone.asked.first() + 30_000, currentTimeSince(phone), "nobody has answered: it is one restart")
        }

    private companion object {
        fun pathOver(ip: String) =
            SelectedPath.Known(CandidatePair(IceCandidate.host(addressOf(ip, 4000)), IceCandidate.host(addressOf(BOB, 5000))))

        val PATH = pathOver(WIFI)
        val OTHER_PATH = pathOver(MOBILE)
        const val WIFI = ALICE
        const val MOBILE = "10.0.0.9"
        const val OPERATORS = "10.0.0.7"

        /** The application's plan never gathers on it. */
        const val LEFT_OUT = "10.0.0.8"
        const val LOOPBACK = "127.0.0.1"
    }
}

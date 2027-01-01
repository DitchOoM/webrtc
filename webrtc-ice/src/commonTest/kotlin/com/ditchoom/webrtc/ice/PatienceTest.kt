package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a connection looks for its path on a network that is slow, dead for a while, or full of refusals (RFC 8863). Two agents, a wire and a clock that
 * is held: nothing here waits.
 */
class PatienceTest {
    private val opened = ArrayList<TwoAgents>()

    @AfterTest
    fun close() = opened.forEach { it.close() }

    private fun agents(
        way: Duration,
        config: IceConfig = IceConfig(),
        aliceIs: IceRole = IceRole.Controlling,
        arrives: (TwoAgents, TransportAddress, TransportAddress) -> Boolean = { _, _, _ -> true },
    ): TwoAgents {
        lateinit var two: TwoAgents
        two = TwoAgents(way, config, aliceIs) { from, to -> arrives(two, from, to) }
        opened += two
        return two
    }

    private val TwoAgents.areConnected get() = alice.isConnected && bob.isConnected

    private fun TwoAgents.failedAt(agent: IceAgent): Duration? {
        val end = elapsed + 5.seconds * 60
        return if (run(end - elapsed) { agent.state is IceConnectionState.Failed }) elapsed else null
    }

    @Test
    fun everyAnswerTakesNineSeconds() {
        for (roundTrip in listOf(3.seconds, 9.seconds)) {
            val two = agents(roundTrip / 2)
            two.signal(PHONE.map(IceCandidate::host), HOME.map(IceCandidate::host))
            assertTrue(two.run(60.seconds) { two.areConnected }, "$roundTrip: ${two.alice.state}, ${two.bob.state}")
        }
    }

    /**
     * To connect is not enough. Answers that take longer than the first repetition say of no check how long its answer took, and a pair that is given up before
     * its answer can be there leaves the two agents going from pair to pair until no consent is left.
     */
    @Test
    fun whereEveryAnswerTakesSecondsTheyStayConnectedAndAgree() {
        for (roundTrip in listOf(1.seconds, 3.seconds, 6.seconds, 9.seconds)) {
            for (aliceIs in IceRole.entries) {
                for (later in listOf(Duration.ZERO, roundTrip, roundTrip * 1.5)) {
                    val two = agents(roundTrip / 2, aliceIs = aliceIs)
                    two.handle(two.bob, IceEvent.SetRemoteCredentials(two.alice.localCredentials))
                    for (own in HOME) two.handle(two.bob, IceEvent.AddLocalCandidate(IceCandidate.host(own)))
                    for (theirs in PHONE) two.handle(two.bob, IceEvent.AddRemoteCandidate(IceCandidate.host(theirs)))
                    two.run(later) { false }
                    two.handle(two.alice, IceEvent.SetRemoteCredentials(two.bob.localCredentials))
                    for (own in PHONE) two.handle(two.alice, IceEvent.AddLocalCandidate(IceCandidate.host(own)))
                    for (theirs in HOME) two.handle(two.alice, IceEvent.AddRemoteCandidate(IceCandidate.host(theirs)))
                    val what = "$roundTrip, $aliceIs, $later"
                    assertTrue(two.run(60.seconds) { two.areConnected }, what)
                    two.run(120.seconds) {
                        assertTrue(two.areConnected, "$what: lost after ${two.elapsed}: ${two.alice.state}, ${two.bob.state}")
                        false
                    }
                    val ofAlice = two.alice.selectedPair
                    val ofBob = two.bob.selectedPair
                    assertEquals(ofAlice?.local?.address to ofAlice?.remote?.address, ofBob?.remote?.address to ofBob?.local?.address, what)
                }
            }
        }
    }

    /**
     * What the phone met: its own address outside is learned by a question that takes nine seconds, and is another four and a half on its way to the peer.
     * Before the peer has sent there, its router lets nothing in.
     */
    @Test
    fun thePeerIsToldWhereWeAreAfterTheAnswerThatTookNineSeconds() {
        for (roundTrip in listOf(3.seconds, 9.seconds)) {
            for (phoneIs in IceRole.entries) {
                var isOpen = false
                val two =
                    agents(roundTrip / 2, aliceIs = phoneIs) { _, from, _ ->
                        if (from == ROUTER) isOpen = true
                        from == ROUTER || isOpen
                    }
                two.handle(two.alice, IceEvent.AddLocalCandidate(IceCandidate.host(MOBILE)))
                two.handle(two.bob, IceEvent.AddLocalCandidate(IceCandidate.host(ROUTER)))
                two.handle(two.alice, IceEvent.SetRemoteCredentials(two.bob.localCredentials))
                two.handle(two.alice, IceEvent.AddRemoteCandidate(IceCandidate.host(ROUTER)))
                two.handle(two.bob, IceEvent.SetRemoteCredentials(two.alice.localCredentials))
                two.run(roundTrip * 1.5) { false }
                two.handle(two.bob, IceEvent.AddRemoteCandidate(IceCandidate.host(MOBILE)))
                assertTrue(two.run(60.seconds) { two.areConnected }, "$roundTrip, $phoneIs: ${two.alice.state}, ${two.bob.state}")
            }
        }
    }

    /** It is asked again at most [LONGEST_GAP] after the network is back, and has its answer a round trip later. */
    @Test
    fun aNetworkThatIsDeadForTwentySecondsAndComesBack() {
        for (dead in listOf(5.seconds, 8.seconds, 16.seconds, 20.seconds, 30.seconds)) {
            val two = agents(50.milliseconds) { two, _, _ -> two.elapsed >= dead }
            two.signal(PHONE.map(IceCandidate::host), HOME.map(IceCandidate::host))
            assertTrue(two.run(60.seconds) { two.areConnected }, "$dead: ${two.alice.state}, ${two.bob.state}")
            assertTrue(two.elapsed <= dead + LONGEST_GAP + 1.seconds, "$dead: connected after ${two.elapsed}")
        }
    }

    /** RFC 8863 section 4: "the ICE agent MUST NOT update a checklist state from Running to Failed, even if there are no pairs left in the checklist". */
    @Test
    fun aPairThatIsRefusedIsAskedAgainAndTheAgentHasNotFailed() {
        val two = agents(10.milliseconds) { _, _, _ -> false }
        val asked = ArrayList<Pair<Duration, StunMessage>>()
        two.watches = { from, message, _ -> if (from == MOBILE && message.isRequest) asked += two.elapsed to message }
        two.signal(listOf(IceCandidate.host(MOBILE)), listOf(IceCandidate.host(ROUTER)))
        var refused = 0
        while (two.elapsed < 39.seconds) {
            two.run(1.milliseconds) { false }
            while (refused <
                asked.size
            ) {
                two.handle(two.alice, IceEvent.DatagramReceived(MOBILE, ROUTER, two.refusalOf(asked[refused++].second)))
            }
            assertEquals(IceConnectionState.Checking, two.alice.state, "after ${two.elapsed}")
        }
        assertTrue(asked.size in 9..11, "every four seconds: ${asked.map { it.first }}")
        assertEquals(asked.size, asked.map { it.second.transactionId }.distinct().size, "each is a check of its own")
        assertEquals(39_500.milliseconds, two.failedAt(two.alice))
    }

    private val StunMessage.isRequest get() = messageType.stunClass == StunClass.Request

    private fun TwoAgents.refusalOf(check: StunMessage): ReadBuffer =
        StunMessageBuilder
            .of(StunClass.ErrorResponse, StunMethod.Binding, check.transactionId)
            .add(RawAttribute.ofErrorCode(StunErrorCode(400, "no")))
            .addMessageIntegrity(utf8Buffer(bob.localCredentials.password.value))
            .addFingerprint()
            .encode()

    /** Where nothing ever answers it ends, and not before the time of RFC 8863. */
    @Test
    fun aPathThatIsNeverThereEndsAfterThirtyNineAndAHalfSeconds() {
        val two = agents(10.milliseconds) { _, _, _ -> false }
        two.signal(PHONE.map(IceCandidate::host), HOME.map(IceCandidate::host))
        assertEquals(39_500.milliseconds, two.failedAt(two.alice))
        assertIs<IceFailureReason.AllPairsFailed>(assertIs<IceConnectionState.Failed>(two.alice.state).reason)
    }

    /** The first answer comes in the last seconds, and the nomination needs one more round trip, which is known by then. */
    @Test
    fun aPairThatAnsweredAtTheEndHasTheTimeForItsNomination() {
        val two = agents(4_500.milliseconds) { two, _, _ -> two.elapsed >= 24.seconds }
        two.signal(listOf(IceCandidate.host(MOBILE)), listOf(IceCandidate.host(ROUTER)))
        val met =
            two.run(80.seconds) {
                assertTrue(two.alice.state !is IceConnectionState.Failed, "failed after ${two.elapsed}, with an answer: ${two.alice.state}")
                two.areConnected
            }
        assertTrue(met, "${two.alice.state}, ${two.bob.state}")
        assertTrue(two.elapsed > 39_500.milliseconds, "it was nominated after ${two.elapsed}, and this test is about later")
    }

    /**
     * The controlled agent's pair answered at the beginning, and the nomination comes [nominatedAfter] that. Then nothing arrives from [deadAfter] the
     * nomination on, for [deadFor], which is shorter than a consent and loses nobody the connection.
     */
    private fun aLateNominationAndASilence(
        nominatedAfter: Duration,
        deadAfter: Duration,
        deadFor: Duration,
    ) {
        var dead = Duration.INFINITE..Duration.INFINITE
        val two = agents(25.milliseconds) { two, _, _ -> two.elapsed !in dead }
        two.losesNominations = true
        two.signal(listOf(IceCandidate.host(MOBILE)), listOf(IceCandidate.host(ROUTER)))
        two.run(nominatedAfter) { false }
        two.losesNominations = false
        two.watches = { from, message, _ ->
            if (from == MOBILE && message.isRequest && dead.start.isInfinite()) {
                val arrives = two.elapsed + 25.milliseconds + deadAfter
                dead = arrives..arrives + deadFor
            }
        }
        two.run(60.seconds) {
            val what = "nominated after $nominatedAfter, dead for $deadFor from $deadAfter later"
            assertTrue(two.bob.state !is IceConnectionState.Failed, "$what: ${two.bob.state} after ${two.elapsed}")
            false
        }
        assertTrue(two.areConnected, "${two.alice.state}, ${two.bob.state}")
    }

    /** Its consent begins with the check that goes out when it is taken into use, and not with the answer from long ago. */
    @Test
    fun aPairThatIsNominatedLongAfterItAnsweredHasAWholeConsent() = aLateNominationAndASilence(10.seconds, 1.seconds, 21.seconds)

    /** What is left of the consent may be too little for one answer that is lost, so the pair is used when it has answered again. */
    @Test
    fun aPairWhoseConsentIsNearlyOverIsAskedBeforeItIsUsed() = aLateNominationAndASilence(26.seconds, Duration.ZERO, 3.seconds)

    /**
     * The addresses are the peer's word, and may be somebody's who never asked for this (RFC 8445 section 19.5.1): with as many as are kept, each of ours
     * asks them no more often in all than the seven times of the RFC's own repetitions, and no more than one goes out each 5 ms.
     */
    @Test
    fun aPeerThatNamesManyAddressesGetsNoMoreChecksThanWithTheRfcsRepetitions() {
        val two = agents(10.milliseconds) { _, _, _ -> false }
        val asked = ArrayList<Duration>()
        two.watches = { from, message, _ -> if (from in OURS && message.isRequest) asked += two.elapsed }
        two.signal(OURS.map(IceCandidate::host), (1..100).map { IceCandidate.host(literal("203.0.113.$it", 9)) })
        two.run(5.seconds * 60) { false }
        assertTrue(asked.size <= OURS.size * 100 * 7, "${asked.size} checks")
        val inASecond = asked.groupBy { it.inWholeSeconds }.maxOf { it.value.size }
        assertTrue(inASecond <= 200, "$inASecond in one second")
    }

    /** Where the host has no address there is nothing to be patient for. */
    @Test
    fun withoutAnAddressItEndsAtOnce() {
        val two = agents(10.milliseconds)
        two.handle(two.alice, IceEvent.SetRemoteCredentials(two.bob.localCredentials))
        two.handle(two.alice, IceEvent.NoLocalEnds(CandidateGeneration.Untagged))
        assertEquals(IceConnectionState.Failed(IceFailureReason.NoLocalCandidates), two.alice.state)
        assertEquals(Duration.ZERO, two.elapsed)
    }

    /**
     * Networks of every kind: how long a way takes, how much is lost, when nothing arrives, which addresses are dead, which router lets in only whom it was
     * sent to. One that carries again [LONGEST_GAP] and a few round trips before the patience ends connects, and for the minute after that, in which it
     * carries, both keep a path on which what they send arrives.
     */
    private fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(shard: Int) {
        val late = ArrayList<String>()
        val lost = ArrayList<String>()
        for (seed in shard * WORLDS_A_TEST + 1..(shard + 1) * WORLDS_A_TEST) {
            val random = Random(seed)
            val way = listOf(5, 25, 80, 250, 700, 1_500, 3_000, 4_500)[random.nextInt(8)].milliseconds
            val back = random.nextInt(maxOf(1, 28_000 - way.inWholeMilliseconds.toInt() * 8)).milliseconds
            val dead = if (random.nextBoolean()) emptySet() else setOf(PHONE[1], HOME[1])
            val lossUntilBack = random.nextInt(50, 101)
            val guarded = random.nextBoolean()
            val let = HashSet<Pair<TransportAddress, TransportAddress>>()

            fun carries(
                from: TransportAddress,
                to: TransportAddress,
            ) = (!guarded || from in HOME || to to from in let) && from !in dead && to !in dead
            val two =
                agents(way, aliceIs = if (random.nextBoolean()) IceRole.Controlling else IceRole.Controlled) { two, from, to ->
                    let += from to to
                    carries(from, to) && (two.elapsed >= back || random.nextInt(100) >= lossUntilBack)
                }
            two.signal(PHONE.map(IceCandidate::host), HOME.map(IceCandidate::host))
            val isThere = two.run(back + LONGEST_GAP + way * 8 + 1.seconds) { two.areConnected }
            val world = "$seed: way $way, back at $back, dead $dead, guarded $guarded"
            if (!isThere) late += "$world: ${two.alice.state}, ${two.bob.state}"
            two.run((back - two.elapsed).coerceAtLeast(Duration.ZERO)) { false }
            repeat(if (isThere) 60 else 0) {
                two.run(1.seconds) { false }
                for (side in listOf(two.alice, two.bob)) {
                    val pair = (side.carrier() as? DataCarrier.Riding)?.pair
                    val arrives = side.isConnected && pair != null && carries(pair.local.base, pair.remote.address)
                    if (!arrives && lost.lastOrNull()?.startsWith("$seed:") != true) lost += "$world: ${side.state} after ${two.elapsed}"
                }
            }
        }
        assertEquals(emptyList(), late)
        assertEquals(emptyList(), lost, "${lost.size} of $WORLDS_A_TEST")
    }

    // The worlds in 40 tests of 75: all 3 000 in one hold a browser's thread for so long that its test runner takes the browser for dead (its ping is not
    // answered), and are more than a minute of a slow runner.

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1To75() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(0)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds76To150() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(1)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds151To225() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(2)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds226To300() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(3)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds301To375() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(4)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds376To450() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(5)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds451To525() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(6)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds526To600() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(7)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds601To675() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(8)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds676To750() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(9)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds751To825() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(10)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds826To900() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(11)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds901To975() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(12)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds976To1050() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(13)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1051To1125() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(14)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1126To1200() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(15)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1201To1275() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(16)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1276To1350() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(17)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1351To1425() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(18)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1426To1500() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(19)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1501To1575() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(20)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1576To1650() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(21)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1651To1725() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(22)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1726To1800() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(23)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1801To1875() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(24)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1876To1950() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(25)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds1951To2025() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(26)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2026To2100() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(27)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2101To2175() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(28)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2176To2250() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(29)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2251To2325() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(30)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2326To2400() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(31)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2401To2475() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(32)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2476To2550() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(33)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2551To2625() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(34)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2626To2700() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(35)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2701To2775() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(36)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2776To2850() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(37)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2851To2925() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(38)

    @Test
    fun aNetworkThatCarriesAgainInTimeConnectsAndStaysSoWorlds2926To3000() = aNetworkThatCarriesAgainInTimeConnectsAndStaysSo(39)

    @Test
    fun theShardsAreAllTheWorlds() = assertEquals(WORLDS, 40 * WORLDS_A_TEST)

    private companion object {
        val MOBILE = literal("100.64.0.1", 4000)
        val ROUTER = literal("192.0.2.9", 5000)
        val PHONE = listOf(MOBILE, literal("198.51.100.7", 4001))
        val HOME = listOf(ROUTER, literal("10.0.0.2", 5001))

        val OURS = PHONE + literal("100.64.0.2", 4002)

        val LONGEST_GAP = 4.seconds
        const val WORLDS = 3_000
        const val WORLDS_A_TEST = 75
    }
}

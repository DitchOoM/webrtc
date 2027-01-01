package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.EveryOrderTest.Who.Alice
import com.ditchoom.webrtc.EveryOrderTest.Who.Bob
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Every order of offers, answers, restarts, rollbacks and close between two peers, from a new pair and from a connected one. After each
 * step both peers are in the state the browser's table names, everything the table refuses is refused without a trace, so is an answer that
 * is none to the offer there is, and on a connected pair data still flows. An answer may be lost, and an old one may come in place of the
 * right one. After the last step what is left open is taken back, one ordinary round connects the two, and when both are closed every
 * buffer, end and relay is back.
 */
class EveryOrderTest {
    enum class Who { Alice, Bob }

    private enum class Act {
        WantRestart,
        Offer,
        TakeOffer,
        Provisional,
        Answer,
        TakeAnswer,

        /** An answer to an offer that is over, for the one there is. Whether it fits is decided by what is in it, so it is a last step. */
        TakeOldAnswer,
        Rollback,
        Close,
    }

    private data class Step(
        val who: Who,
        val act: Act,
    ) {
        override fun toString(): String = "$who.$act"
    }

    private enum class Start { New, Connected }

    /** One peer as the signalling sees it. */
    private class Peer(
        val pc: NativePeerConnection,
    ) {
        var state: SignalingState = SignalingState.Stable

        /** Its last offer, while it stands. */
        var offer: String? = null

        /** Its last answer, and the offer that was for. */
        var answer: Answer? = null

        /** Every answer it has given. */
        val answers = ArrayList<Answer>()

        /** The offer of the other one's it has taken. */
        var taken: String? = null
        var settled = false
    }

    private class Answer(
        val to: String,
        val type: SdpType,
        val sdp: String,
    )

    private class World(
        private val test: TestScope,
    ) {
        val memory = List(6) { LeakTrackingFactory() }
        val net = test.testNet()
        val turn = SlowTurnServer(addressOf("10.0.0.91", 3478), answerAfterMillis = 0)
        val peers: TwoPeers
        val byName: Map<Who, Peer>

        init {
            net.serve(test.backgroundScope, turn, BufferFactory.Default, turnAt)
            peers = TwoPeers(test.backgroundScope, net, peer(ALICE, 4000, memory.take(3)), peer(BOB, 5000, memory.drop(3)))
            byName = mapOf(Alice to Peer(peers.alice), Bob to Peer(peers.bob))
        }

        private fun peer(
            ip: String,
            firstPort: Int,
            memory: List<LeakTrackingFactory>,
        ): NativePeerConnection {
            var port = firstPort
            return session(
                test.backgroundScope,
                net,
                IceGatheringPolicy {
                    GatherPlan(listOf(addressOf(ip, port++)), turnServers = listOf(TurnServer(turnAt, "user", "secret")))
                },
                PureKotlinDtls(DtlsConfig(bufferFactory = memory[0])),
                PeerConnectionConfig.Default
                    .withIce(IceConfig(bufferFactory = memory[1]))
                    .withSctp(SctpConfig(bufferFactory = memory[2])),
            )
        }

        fun of(who: Who): Peer = byName.getValue(who)

        fun other(who: Who): Peer = of(if (who == Alice) Bob else Alice)

        /** Whether [step] can be taken now by an application that does what it should. */
        fun allows(step: Step): Boolean {
            val me = of(step.who)
            val you = other(step.who)
            if (me.state == SignalingState.Closed || you.state == SignalingState.Closed) return false
            return when (step.act) {
                Act.WantRestart -> me.settled && me.state == SignalingState.Stable
                Act.Offer -> accepts(me.state, SignallingCall.SetLocalOffer)
                Act.TakeOffer -> you.offer != null && accepts(me.state, SignallingCall.SetRemoteOffer)
                Act.Provisional -> me.state == SignalingState.HaveRemoteOffer
                Act.Answer -> accepts(me.state, SignallingCall.SetLocalAnswer)
                Act.TakeAnswer ->
                    you.answer?.to == me.offer && you.answer != null && accepts(me.state, SignallingCall.SetRemoteAnswer)
                Act.TakeOldAnswer -> me.state == SignalingState.HaveLocalOffer && you.answers.any { it.to != me.offer }
                Act.Rollback -> accepts(me.state, SignallingCall.SetLocalRollback)
                Act.Close -> true
            }
        }

        private fun accepts(
            state: SignalingState,
            call: SignallingCall,
        ): Boolean = call.outcomeIn(state) is SignallingOutcome.Accepted

        suspend fun take(step: Step) {
            val me = of(step.who)
            val you = other(step.who)
            when (step.act) {
                Act.WantRestart -> me.pc.restartIce()
                Act.Offer -> {
                    val offer =
                        me.pc
                            .createOffer()
                            .orFail()
                            .sdp
                    me.pc.setLocalDescription(SdpType.Offer, offer).orFail()
                    me.offer = offer
                    me.now(SignallingCall.SetLocalOffer)
                }
                Act.TakeOffer -> {
                    val offer = checkNotNull(you.offer)
                    me.pc.setRemoteDescription(SdpType.Offer, offer).orFail()
                    me.offer = null // gone with the implicit rollback, if there was one
                    me.taken = offer
                    me.now(SignallingCall.SetRemoteOffer)
                }
                Act.Provisional -> me.answer(SdpType.PrAnswer, SignallingCall.SetLocalPrAnswer)
                Act.Answer -> me.answer(SdpType.Answer, SignallingCall.SetLocalAnswer)
                Act.TakeAnswer -> {
                    val answer = checkNotNull(you.answer)
                    me.pc.setRemoteDescription(answer.type, answer.sdp).orFail()
                    me.settled = true
                    val final = answer.type == SdpType.Answer
                    me.now(if (final) SignallingCall.SetRemoteAnswer else SignallingCall.SetRemotePrAnswer)
                    if (final) me.offer = null
                }
                Act.TakeOldAnswer -> {
                    val old = you.answers.last { it.to != me.offer }
                    me.pc.setRemoteDescription(SdpType.Answer, old.sdp).fold({
                        me.settled = true
                        me.offer = null
                        me.now(SignallingCall.SetRemoteAnswer)
                    }, { refused ->
                        assertIs<UnusableDescription>(refused)
                        // It does not fit, and the offer still waits.
                    })
                }
                Act.Rollback -> {
                    me.pc.rollback().orFail()
                    me.offer = null
                    me.now(SignallingCall.SetLocalRollback)
                }
                Act.Close -> {
                    me.pc.close()
                    me.state = SignalingState.Closed
                }
            }
            test.testScheduler.runCurrent()
            // The other one is told by the association, when there is one, and is closed as if it had closed itself.
            if (step.act == Act.Close && you.pc.connectionState.value == PeerConnectionState.Closed(Side.Peer)) {
                assertTrue(me.settled && you.settled)
                you.state = SignalingState.Closed
            }
        }

        private suspend fun Peer.answer(
            type: SdpType,
            call: SignallingCall,
        ) {
            val sdp = pc.createAnswer().orFail().sdp
            pc.setLocalDescription(type, sdp).orFail()
            answer = Answer(checkNotNull(taken), type, sdp).also { answers += it }
            settled = true
            now(call)
        }

        private fun Peer.now(call: SignallingCall) {
            state = assertIs<SignallingOutcome.Accepted>(call.outcomeIn(state)).state
        }

        /** Makes every call the table refuses in this state, and one that only writes text: none leaves a trace. */
        suspend fun assertOnlyTheTable(who: Who) {
            val peer = of(who)
            assertEquals(peer.state, peer.pc.negotiation.value.state)
            val before = Triple(peer.pc.connectionState.value, net.everOpened.size, net.openEnds)
            for (call in SignallingCall.entries) {
                when (call.outcomeIn(peer.state)) {
                    is SignallingOutcome.Accepted -> {
                        // The ones that write text, and the ones that a closed connection takes, change nothing.
                        val harmless = call in TEXT || call == SignallingCall.AddIceCandidate || peer.state == SignalingState.Closed
                        if (harmless) peer.pc.make(call).orFail()
                    }
                    SignallingOutcome.InvalidState -> {
                        if (peer.state == SignalingState.Closed) {
                            val byPeer = peer.pc.connectionState.value == PeerConnectionState.Closed(Side.Peer)
                            val end = Ended(ConnectionEnd.Closed(if (byPeer) Side.Peer else Side.Here))
                            assertEquals(end, failureOf("$call") { peer.pc.make(call) })
                        } else {
                            assertEquals(peer.state, refusingStateOf("$call in ${peer.state}") { peer.pc.make(call) })
                        }
                    }
                }
            }
            assertOnlyAnAnswer(who)
            test.testScheduler.runCurrent()
            assertEquals(before, Triple(peer.pc.connectionState.value, net.everOpened.size, net.openEnds))
            assertEquals(peer.state, peer.pc.negotiation.value.state)
        }

        /** Shows [who] the answer it waits for with something in it that makes it none, in every way there is. */
        private suspend fun assertOnlyAnAnswer(who: Who) {
            val me = of(who)
            val right = other(who).answer?.takeIf { it.to == me.offer && me.state == SignalingState.HaveLocalOffer } ?: return
            val offers = ufragOf(checkNotNull(me.offer))
            val wrong =
                buildList {
                    add(right.sdp.replace("a=setup:active", "a=setup:actpass").replace("a=setup:passive", "a=setup:actpass"))
                    add(
                        right.sdp
                            .lines()
                            .filterNot { it.startsWith("a=ice-pwd:") }
                            .joinToString("\r\n"),
                    )
                    val settled = (me.pc.negotiation.value as Negotiation.HaveLocalOffer).settled
                    if (settled is Negotiation.Settled.Exchange && ufragOf(settled.local.sdp) != offers) {
                        val old = settled.remote.sdp
                        add(
                            right.sdp
                                .replace(valueOf(right.sdp, "a=ice-ufrag:"), valueOf(old, "a=ice-ufrag:"))
                                .replace(valueOf(right.sdp, "a=ice-pwd:"), valueOf(old, "a=ice-pwd:")),
                        )
                    }
                }
            for (sdp in wrong) unusableOf { me.pc.setRemoteDescription(right.type, sdp) }
        }

        private suspend fun NativePeerConnection.make(call: SignallingCall): Outcome<*, Failure> =
            when (call) {
                SignallingCall.CreateOffer -> createOffer()
                SignallingCall.CreateAnswer -> createAnswer()
                SignallingCall.SetLocalByState -> setLocalDescription()
                SignallingCall.AddIceCandidate -> addIceCandidate(IceTrickle.EndOfCandidates(CandidateGeneration.Untagged))
                SignallingCall.RestartIce -> restartIce().let { Outcome.Ok }
                SignallingCall.CreateDataChannel -> createDataChannel()
                SignallingCall.Close -> close().let { Outcome.Ok }
                SignallingCall.SetLocalOffer -> setLocalDescription(SdpType.Offer, SOME_TEXT)
                SignallingCall.SetLocalPrAnswer -> setLocalDescription(SdpType.PrAnswer, SOME_TEXT)
                SignallingCall.SetLocalAnswer -> setLocalDescription(SdpType.Answer, SOME_TEXT)
                SignallingCall.SetLocalRollback -> rollback()
                SignallingCall.SetRemoteOffer -> setRemoteDescription(SdpType.Offer, SOME_TEXT)
                SignallingCall.SetRemotePrAnswer -> setRemoteDescription(SdpType.PrAnswer, SOME_TEXT)
                SignallingCall.SetRemoteAnswer -> setRemoteDescription(SdpType.Answer, SOME_TEXT)
                SignallingCall.SetRemoteRollback -> rollback()
            }

        /** Ends whatever exchange is open, as an application does whose signalling broke off. */
        suspend fun settleOpenExchanges() {
            for (who in Who.entries) {
                when (of(who).state) {
                    SignalingState.HaveLocalOffer, SignalingState.HaveRemoteOffer -> take(Step(who, Act.Rollback))
                    SignalingState.HaveLocalPrAnswer -> take(Step(who, Act.Answer))
                    SignalingState.HaveRemotePrAnswer -> {
                        val you = if (who == Alice) Bob else Alice
                        if (other(who).answer?.type == SdpType.PrAnswer) take(Step(you, Act.Answer))
                        take(Step(who, Act.TakeAnswer))
                    }
                    SignalingState.Stable, SignalingState.Closed -> Unit
                }
            }
        }

        suspend fun assertEverythingIsBack() {
            for (who in Who.entries) of(who).pc.close()
            delay(5_000) // relays still asked for when it closed come back by then
            assertEquals(setOf(turnAt), net.openEnds)
            assertEquals(0, turn.live, "${turn.granted} relays granted")
            for ((i, factory) in memory.withIndex()) {
                if (factory.allocations > 0) {
                    factory.assertNoLeaks("seam $i")
                    factory.assertPoolDrained("seam $i")
                }
                factory.free()
            }
        }

        private companion object {
            val turnAt = addressOf("10.0.0.91", 3478)
        }
    }

    private suspend fun TestScope.follow(
        start: Start,
        steps: List<Step>,
    ) {
        val world = World(this)
        var channel: DataChannel? = null
        if (start == Start.Connected) {
            channel = world.peers.connect()
            for (who in Who.entries) world.of(who).settled = true
        }
        for (step in steps) {
            assertTrue(world.allows(step), "$step is a step here")
            world.take(step)
            for (who in Who.entries) {
                world.assertOnlyTheTable(who)
                val peer = world.of(who)
                val state = peer.pc.connectionState.value
                if (start == Start.New && !peer.settled && peer.offer == null && peer.state != SignalingState.Closed) {
                    assertEquals(PeerConnectionState.New, state, "$who has nothing on the wire")
                }
            }
            if (channel != null && step.act != Act.Close) assertEquals("$step", TwoPeers.echo(channel, "$step"))
        }
        if (Who.entries.none { world.of(it).state == SignalingState.Closed }) {
            world.settleOpenExchanges()
            // Where only one has a session, it makes the offer: the other one then chooses the DTLS role anew.
            val from = if (world.of(Bob).settled && !world.of(Alice).settled) Bob else Alice
            world.peers.negotiate(world.of(from).pc, world.other(from).pc)
            TwoPeers.connected(world.peers.alice)
            TwoPeers.connected(world.peers.bob)
            if (channel != null) assertEquals("in the end", TwoPeers.echo(channel, "in the end"))
        }
        world.assertEverythingIsBack()
    }

    /** Walks every sequence of [length] steps, or fewer where nothing can follow, each in a world of its own; how many there were. */
    private fun everyOrder(
        start: Start,
        length: Int,
        part: Int = 0,
        of: Int = 1,
    ): Int {
        val orders = Signalling(start).sequences(length)
        for ((i, steps) in orders.withIndex()) if (i % of == part) walk(start, steps, "$steps")
        return orders.size
    }

    private fun walk(
        start: Start,
        steps: List<Step>,
        why: String,
    ) = sessionTest {
        try {
            follow(start, steps)
        } catch (e: Throwable) {
            throw AssertionError("$start, $why: ${e.message}", e)
        }
    }

    /** The two signalling states without any session: enough to know which steps an application can take. */
    private class Signalling(
        private val start: Start,
    ) {
        private data class Side(
            val state: SignalingState = SignalingState.Stable,
            val offer: Int = 0,
            val taken: Int = 0,
            val answerTo: Int = 0,
            val final: Boolean = false,
            val settled: Boolean = false,
            val answered: Set<Int> = emptySet(),
        )

        private data class Both(
            val alice: Side,
            val bob: Side,
            val texts: Int = 0,
        ) {
            fun of(who: Who) = if (who == Alice) alice else bob

            fun with(
                who: Who,
                side: Side,
                texts: Int = this.texts,
            ) = if (who == Alice) copy(alice = side, texts = texts) else copy(bob = side, texts = texts)
        }

        fun sequences(length: Int): List<List<Step>> {
            val new = Side(settled = start == Start.Connected)
            return walk(Both(new, new), emptyList(), length)
        }

        private fun walk(
            at: Both,
            so: List<Step>,
            left: Int,
        ): List<List<Step>> {
            if (left == 0 || so.lastOrNull()?.act == Act.TakeOldAnswer) return listOf(so)
            val next =
                Who.entries.flatMap { who -> Act.entries.map { Step(who, it) } }.mapNotNull { step ->
                    // The two are alike at first, so the first word is alice's.
                    if (so.isEmpty() && step.who == Bob) null else after(at, step)?.let { step to it }
                }
            if (next.isEmpty()) return listOf(so)
            return next.flatMap { (step, state) -> walk(state, so + step, left - 1) }
        }

        private fun after(
            at: Both,
            step: Step,
        ): Both? {
            val me = at.of(step.who)
            val you = at.of(if (step.who == Alice) Bob else Alice)
            if (me.state == SignalingState.Closed || you.state == SignalingState.Closed) return null

            fun next(call: SignallingCall): SignalingState? = (call.outcomeIn(me.state) as? SignallingOutcome.Accepted)?.state
            return when (step.act) {
                Act.WantRestart -> if (me.settled && me.state == SignalingState.Stable) at else null
                Act.Offer ->
                    next(SignallingCall.SetLocalOffer)?.let { at.with(step.who, me.copy(state = it, offer = at.texts + 1), at.texts + 1) }
                Act.TakeOffer ->
                    if (you.offer == 0) {
                        null
                    } else {
                        next(SignallingCall.SetRemoteOffer)?.let { at.with(step.who, me.copy(state = it, offer = 0, taken = you.offer)) }
                    }
                Act.Provisional ->
                    if (me.state != SignalingState.HaveRemoteOffer) {
                        null
                    } else {
                        at.with(step.who, me.answered(SignalingState.HaveLocalPrAnswer, final = false))
                    }
                Act.Answer -> next(SignallingCall.SetLocalAnswer)?.let { at.with(step.who, me.answered(it, final = true)) }
                Act.TakeAnswer ->
                    if (me.offer == 0 || you.answerTo != me.offer) {
                        null
                    } else {
                        next(if (you.final) SignallingCall.SetRemoteAnswer else SignallingCall.SetRemotePrAnswer)?.let {
                            at.with(step.who, me.copy(state = it, offer = if (you.final) 0 else me.offer, settled = true))
                        }
                    }
                Act.TakeOldAnswer ->
                    at.takeIf { me.state == SignalingState.HaveLocalOffer && you.answered.any { it != me.offer } }
                Act.Rollback -> next(SignallingCall.SetLocalRollback)?.let { at.with(step.who, me.copy(state = it, offer = 0)) }
                Act.Close -> at.with(step.who, me.copy(state = SignalingState.Closed))
            }
        }

        private fun Side.answered(
            state: SignalingState,
            final: Boolean,
        ) = copy(state = state, answerTo = taken, final = final, settled = true, answered = answered + taken)
    }

    @Test
    fun everyOrderFromANewPair() = assertTrue(everyOrder(Start.New, NEW_STEPS) > 100)

    // In three parts, for all of them together are more than a browser's thread or a slow runner is to be asked for in one test.
    @Test
    fun everyOrderFromAConnectedPair0() = assertTrue(everyOrder(Start.Connected, CONNECTED_STEPS, 0, 3) > 100)

    @Test
    fun everyOrderFromAConnectedPair1() = assertTrue(everyOrder(Start.Connected, CONNECTED_STEPS, 1, 3) > 100)

    @Test
    fun everyOrderFromAConnectedPair2() = assertTrue(everyOrder(Start.Connected, CONNECTED_STEPS, 2, 3) > 100)

    /** Orders longer than the ones above, each with the reason it is here. */
    @Test
    fun namedOrders() {
        val rows =
            mapOf(
                "glare: both offer at once, bob is polite, his offer gives way" to
                    listOf(Alice to Act.Offer, Bob to Act.Offer, Bob to Act.TakeOffer, Bob to Act.Answer, Alice to Act.TakeAnswer),
                "glare: both offer at once, alice is polite" to
                    listOf(Alice to Act.Offer, Bob to Act.Offer, Alice to Act.TakeOffer, Alice to Act.Answer, Bob to Act.TakeAnswer),
                "glare: both give way, and one offers again" to
                    listOf(
                        Alice to Act.Offer,
                        Bob to Act.Offer,
                        Alice to Act.Rollback,
                        Bob to Act.Rollback,
                        Bob to Act.Offer,
                        Alice to Act.TakeOffer,
                        Alice to Act.Answer,
                        Bob to Act.TakeAnswer,
                    ),
                "glare after glare: the polite one offers again and is met again" to
                    listOf(
                        Alice to Act.Offer,
                        Bob to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Alice to Act.TakeAnswer,
                        Bob to Act.Offer,
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Alice to Act.TakeAnswer,
                    ),
                "a provisional answer, then the final one" to
                    listOf(
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Provisional,
                        Alice to Act.TakeAnswer,
                        Bob to Act.Answer,
                        Alice to Act.TakeAnswer,
                    ),
                "closed between the provisional and the final answer" to
                    listOf(Alice to Act.Offer, Bob to Act.TakeOffer, Bob to Act.Provisional, Alice to Act.TakeAnswer, Bob to Act.Close),
            )
        val lost =
            mapOf(
                "the answer is lost, and the one that gave it offers" to
                    listOf(
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Bob to Act.Offer,
                        Alice to Act.TakeOffer,
                        Alice to Act.Answer,
                        Bob to Act.TakeAnswer,
                    ),
                "and that answer is lost as well" to
                    listOf(
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Bob to Act.Offer,
                        Alice to Act.TakeOffer,
                        Alice to Act.Answer,
                        Bob to Act.Rollback,
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Alice to Act.TakeAnswer,
                    ),
                "the answer to the offer before comes for the one there is" to
                    listOf(
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Alice to Act.Rollback,
                        Alice to Act.Offer,
                        Alice to Act.TakeOldAnswer,
                    ),
                "it comes for a restart, which it does not answer" to
                    listOf(
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Alice to Act.TakeAnswer,
                        Alice to Act.WantRestart,
                        Alice to Act.Offer,
                        Alice to Act.TakeOldAnswer,
                    ),
            )
        val restarts =
            mapOf(
                "both restart at once" to
                    listOf(
                        Alice to Act.WantRestart,
                        Bob to Act.WantRestart,
                        Alice to Act.Offer,
                        Bob to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Alice to Act.TakeAnswer,
                    ),
                "a restart on top of one that is settled, rolled back" to
                    listOf(
                        Alice to Act.WantRestart,
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Answer,
                        Alice to Act.TakeAnswer,
                        Bob to Act.WantRestart,
                        Bob to Act.Offer,
                        Alice to Act.TakeOffer,
                        Alice to Act.Rollback,
                        Bob to Act.Rollback,
                    ),
                "a restart offered, wanted again and offered again" to
                    listOf(
                        Alice to Act.WantRestart,
                        Alice to Act.Offer,
                        Alice to Act.Rollback,
                        Alice to Act.WantRestart,
                        Alice to Act.Offer,
                        Alice to Act.Offer,
                        Bob to Act.TakeOffer,
                        Bob to Act.Provisional,
                        Alice to Act.TakeAnswer,
                    ),
            )
        for ((why, row) in rows + lost) for (start in Start.entries) row(start, row, why)
        for ((why, row) in restarts) row(Start.Connected, row, why)
    }

    private fun row(
        start: Start,
        row: List<Pair<Who, Act>>,
        why: String,
    ) = walk(start, row.map { (who, act) -> Step(who, act) }, why)

    private companion object {
        const val NEW_STEPS = 4
        const val CONNECTED_STEPS = 4

        val TEXT = setOf(SignallingCall.CreateOffer, SignallingCall.CreateAnswer)

        /** A description of nobody's; it is well formed, so it is the state that refuses it. */
        val SOME_TEXT =
            listOf(
                "v=0",
                "o=- 1 1 IN IP4 127.0.0.1",
                "s=-",
                "t=0 0",
                "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
                "c=IN IP4 0.0.0.0",
                "a=ice-ufrag:abcd",
                "a=ice-pwd:abcdefghijklmnopqrstuvwx",
                "a=fingerprint:sha-256 " + List(32) { "5A" }.joinToString(":"),
                "a=setup:active",
                "a=mid:0",
            ).joinToString("\r\n", postfix = "\r\n")
    }
}

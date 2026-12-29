@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.asErrorCode
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * We are controlled and prefer one of our addresses for 1.5 seconds, and the peer that chooses is a browser. Each peer here does what its engine's source
 * says about a check with USE-CANDIDATE and about the answers to it; nothing is lost but what goes to or from an address that is dead.
 */
class BrowserNominatesTest {
    private class Answer(
        val error: Int,
    )

    /** One pair of the browser's: from its one address to [to], an address of ours. */
    private abstract inner class Peer {
        lateinit var world: World

        /** When it has something to do next. */
        abstract fun nextAt(): Duration

        abstract fun act()

        abstract fun answered(
            to: TransportAddress,
            id: TransactionId,
            answer: Answer,
        )

        abstract fun checked(to: TransportAddress)

        /** The pair it sends its data over. */
        abstract fun uses(): TransportAddress?
    }

    /**
     * Firefox (nICEr). It nominates with every check (nricectx.cpp). A check goes out after 0, 100, 300, 700, 1500, 3100 and 6300 ms and has failed 1.6 s
     * later (stun_client_ctx.c). An error other than 487 fails the pair for good (ice_candidate_pair.c); a check of ours brings it back, once.
     */
    private inner class Firefox(
        vararg ours: TransportAddress,
    ) : Peer() {
        private inner class Pair(
            val to: TransportAddress,
        ) {
            var state = "waiting"
            var id = TransactionId(0u, 0u, 0u)
            var since = Duration.ZERO
            var sent = 0
            var triggered = false
        }

        private val pairs = ours.map { Pair(it) }
        val failedByAnError = ArrayList<TransportAddress>()
        private val offsets = listOf(0, 100, 300, 700, 1500, 3100, 6300, 7900).map { it.milliseconds }

        private fun due(pair: Pair): Duration =
            when (pair.state) {
                "waiting" -> world.elapsed
                "asking" -> pair.since + offsets[pair.sent]
                else -> Duration.INFINITE
            }

        override fun nextAt() = pairs.minOf { due(it) }

        override fun act() {
            for (pair in pairs) {
                if (due(pair) > world.elapsed) continue
                if (pair.state == "waiting") {
                    pair.state = "asking"
                    pair.id = world.newId()
                    pair.since = world.elapsed
                    pair.sent = 0
                }
                if (++pair.sent == offsets.size) pair.state = "failed" else world.check(pair.to, pair.id, nominates = true)
            }
        }

        override fun answered(
            to: TransportAddress,
            id: TransactionId,
            answer: Answer,
        ) {
            val pair = pairs.single { it.to == to }
            if (pair.id != id || pair.state != "asking") return
            pair.state = if (answer.error == 0) "succeeded" else "failed"
            if (answer.error != 0) failedByAnError += to
        }

        override fun checked(to: TransportAddress) {
            val pair = pairs.single { it.to == to }
            if (pair.triggered || pair.state == "succeeded") return
            pair.triggered = true
            pair.state = "waiting"
        }

        override fun uses() = pairs.firstOrNull { it.state == "succeeded" }?.to
    }

    /**
     * libwebrtc, in Chrome and in Safari. It asks each connection again and again, each time with a new id, and nominates with it when there is none in use
     * that works, or when this one is in use or has a higher priority than that (basic_ice_controller.cc). After 500 it asks again, and 400 destroys the
     * connection (connection.cc). [prefers] is its order, the best one first.
     */
    private inner class Libwebrtc(
        private vararg val prefers: TransportAddress,
    ) : Peer() {
        private val writable = LinkedHashSet<TransportAddress>()
        val destroyed = ArrayList<TransportAddress>()
        private var round = 0

        override fun nextAt() = EACH * round

        override fun act() {
            round++
            val at = prefers.indexOfFirst { it == uses() }
            for ((index, to) in prefers.withIndex()) if (to !in destroyed) world.check(to, world.newId(), nominates = at < 0 || index <= at)
        }

        override fun answered(
            to: TransportAddress,
            id: TransactionId,
            answer: Answer,
        ) {
            when (answer.error) {
                0 -> writable += to
                500 -> Unit
                else -> {
                    destroyed += to
                    writable -= to
                }
            }
        }

        override fun checked(to: TransportAddress) = Unit

        override fun uses() = prefers.firstOrNull { it in writable }
    }

    private inner class World(
        val peer: Peer,
        ours: List<TransportAddress>,
        dead: Set<TransportAddress> = emptySet(),
        preferred: TransportAddress = PREFERRED,
    ) {
        private val dead = dead.toMutableSet()
        private val factory = BufferFactory.managed()
        private val agent = IceAgent(IceRole.Controlled, Random(1), IceConfig(bufferFactory = factory))
        private val theirs = IceCredentials(Ufrag("brow"), IcePassword("a-password-of-the-browser"))
        private val ids = Random(7)
        private val start = Instant.fromEpochSeconds(0)
        var elapsed = Duration.ZERO
            private set

        /** Our error answers, by address. */
        val errors = ArrayList<Pair<TransportAddress, Int>>()

        init {
            peer.world = this
            ours.forEach { take(IceEvent.AddLocalCandidate(IceCandidate.host(it))) }
            take(IceEvent.Prefer(setOf(preferred.ip)))
            take(IceEvent.SetRemoteCredentials(theirs))
            take(IceEvent.AddRemoteCandidate(IceCandidate.host(BROWSER)))
        }

        fun newId() = transactionId(ids)

        private fun password(of: IceCredentials) = utf8Buffer(of.password.value)

        fun check(
            to: TransportAddress,
            id: TransactionId,
            nominates: Boolean,
        ) {
            if (to in dead) return
            val builder =
                StunMessageBuilder
                    .of(StunClass.Request, StunMethod.Binding, id, factory)
                    .addText(StunAttributeType.Username, "${agent.localCredentials.ufrag.value}:${theirs.ufrag.value}")
                    .addUInt(IceAttributes.PRIORITY, 1u)
                    .addULong(IceAttributes.ICE_CONTROLLING, 1uL)
            if (nominates) builder.addFlag(IceAttributes.USE_CANDIDATE)
            val check = builder.addMessageIntegrity(password(agent.localCredentials)).addFingerprint().encode()
            take(IceEvent.DatagramReceived(to, BROWSER, check))
        }

        private fun take(event: IceEvent) {
            for (output in agent.handle(event, start + elapsed).filterIsInstance<IceOutput.Transmit>()) {
                if (output.fromBase in dead) continue
                val message = (StunMessage.decode(output.data.slice()) as StunDecodeResult.Success).message
                val code = message.attributes.firstOrNull { it.type == StunAttributeType.ErrorCode }
                val error = code?.asErrorCode()?.code ?: 0
                val id = message.transactionId
                if (message.messageType.stunClass == StunClass.Request) {
                    peer.checked(output.fromBase)
                    take(IceEvent.DatagramReceived(output.fromBase, BROWSER, answerTo(id)))
                } else {
                    if (error != 0) errors += output.fromBase to error
                    peer.answered(output.fromBase, id, Answer(error))
                }
            }
        }

        private fun answerTo(id: TransactionId) =
            StunMessageBuilder
                .of(StunClass.SuccessResponse, StunMethod.Binding, id, factory)
                .addMessageIntegrity(password(theirs))
                .addFingerprint()
                .encode()

        fun runTo(end: Duration) {
            while (true) {
                val ours = agent.nextDeadline(start + elapsed)?.let { it - start } ?: Duration.INFINITE
                val next = maxOf(elapsed, minOf(ours, peer.nextAt()))
                if (next > end) break
                elapsed = next
                if (ours <= next) take(IceEvent.TimerFired)
                if (peer.nextAt() <= next) peer.act()
            }
            elapsed = end
        }

        /** Nothing arrives at [end] or leaves it any more. */
        fun dies(end: TransportAddress) {
            dead += end
        }

        /** The socket of [end], one of ours, is closed under it. */
        fun closes(end: TransportAddress) {
            dead += end
            take(IceEvent.LocalEndLost(end))
        }

        /** The pair on [end] is kept ready beside the one in use. */
        fun keepsReady(end: TransportAddress) {
            val now = start + elapsed
            agent.keepSecond(agent.mayBeSecond(now).single { it.pair.local.base == end }.pair, now)
        }

        val state: IceConnectionState get() = agent.state

        /** Where our data goes from. */
        val stands: TransportAddress? get() = agent.selectedPair?.local?.base
    }

    @Test
    fun firefoxMovesToThePreferredAddress() {
        val firefox = Firefox(OLD, PREFERRED)
        val world = World(firefox, listOf(OLD, PREFERRED))
        world.runTo(1.seconds)
        assertEquals(PREFERRED, world.stands)
        assertEquals(PREFERRED, firefox.uses())
        assertEquals(listOf(OLD to 400), world.errors.distinct(), "the old address is out of use, and Firefox may forget it")
    }

    /** An error would fail the pair for good while it is the only one that can work. */
    @Test
    fun firefoxKeepsThePairThatWaitsWhenThePreferredAddressIsDead() {
        val firefox = Firefox(OLD, PREFERRED)
        val world = World(firefox, listOf(OLD, PREFERRED), dead = setOf(PREFERRED))
        world.runTo(1_499.milliseconds)
        assertEquals(null, world.stands)
        assertEquals(emptyList(), world.errors)
        world.runTo(1_600.milliseconds)
        assertEquals(OLD, world.stands)
        assertEquals(OLD, firefox.uses())
        assertEquals(emptyList(), firefox.failedByAnError)
    }

    /** The better connection is nominated by its first check, so nothing tells it that the old address works before the preferred one had its time. */
    @Test
    fun libwebrtcMovesToThePreferredAddress() {
        for (order in listOf(arrayOf(OLD, PREFERRED), arrayOf(PREFERRED, OLD))) {
            val browser = Libwebrtc(*order)
            val world = World(browser, listOf(OLD, PREFERRED))
            world.runTo(1.seconds)
            assertEquals(PREFERRED, world.stands)
            assertEquals(PREFERRED, browser.uses())
            assertTrue(world.errors.all { it == OLD to 400 }, "${world.errors}")
        }
    }

    @Test
    fun libwebrtcTakesTheOldAddressWhenThePreferredOneIsDead() {
        for (order in listOf(arrayOf(OLD, PREFERRED), arrayOf(PREFERRED, OLD))) {
            val browser = Libwebrtc(*order)
            val world = World(browser, listOf(OLD, PREFERRED), dead = setOf(PREFERRED))
            world.runTo(1_499.milliseconds)
            assertEquals(null, world.stands)
            world.runTo(1_700.milliseconds)
            assertEquals(OLD, world.stands)
            assertEquals(OLD, browser.uses())
            assertEquals(emptyList(), browser.destroyed)
        }
    }

    /**
     * It has asked the address that waits before, without a nomination, and knows that it works. Now it wants to use it, and is told to try again: that is no
     * reason to give it up.
     */
    @Test
    fun libwebrtcIsToldToTryAgainWhereItKnowsThatThePairWorks() {
        val browser = Libwebrtc(THIRD, OLD)
        val world = World(browser, listOf(THIRD, OLD, PREFERRED), dead = setOf(PREFERRED, THIRD))
        world.check(OLD, world.newId(), nominates = false)
        assertEquals(OLD, browser.uses())
        world.runTo(1_499.milliseconds)
        assertEquals(setOf(OLD to 500), world.errors.toSet())
        assertEquals(emptyList(), browser.destroyed)
        world.runTo(1_700.milliseconds)
        assertEquals(OLD, world.stands)
    }

    /** One that does what a test says. */
    private inner class Told : Peer() {
        override fun nextAt() = Duration.INFINITE

        override fun act() = Unit

        override fun answered(
            to: TransportAddress,
            id: TransactionId,
            answer: Answer,
        ) = Unit

        override fun checked(to: TransportAddress) = Unit

        override fun uses(): TransportAddress? = null
    }

    /** We say that there is no path, and take the pair the browser goes over to as soon as it nominates that. */
    @Test
    fun aBrowserThatNominatesAnotherPairAfterOurSocketDiedBringsUsBack() {
        val world = World(Told(), listOf(OLD, THIRD), dead = setOf(PREFERRED))
        world.runTo(2.seconds)
        world.check(OLD, world.newId(), nominates = true)
        world.check(THIRD, world.newId(), nominates = false)
        assertEquals(OLD, world.stands)
        world.closes(OLD)
        assertEquals(IceConnectionState.Failed(IceFailureReason.LocalEndLost(OLD)), world.state)
        world.runTo(3.seconds)
        world.check(THIRD, world.newId(), nominates = false)
        assertEquals(null, world.stands, "it only asks")
        world.check(THIRD, world.newId(), nominates = true)
        assertEquals(THIRD, world.stands)
        assertTrue(world.state is IceConnectionState.Connected || world.state is IceConnectionState.Completed, "${world.state}")
    }

    /**
     * The pair on the address we prefer works, and one of a higher priority is kept ready on the network the data has left. A browser that nominates it once
     * does not take the data back there; when the preferred one is dead too, we follow.
     */
    @Test
    fun whatIsKeptReadyDoesNotTakeTheDataBackByANomination() {
        val world = World(Told(), listOf(OLD, THIRD), preferred = OLD)
        world.check(OLD, world.newId(), nominates = true)
        world.runTo(10.seconds)
        assertEquals(OLD, world.stands)
        world.keepsReady(THIRD)
        world.runTo(11.seconds)
        world.check(THIRD, world.newId(), nominates = true)
        world.runTo(20.seconds)
        assertEquals(OLD, world.stands)
        world.dies(OLD)
        world.check(THIRD, world.newId(), nominates = true)
        world.runTo(23.seconds)
        assertEquals(THIRD, world.stands)
    }

    private companion object {
        val EACH = 100.milliseconds
        val BROWSER = literal("10.0.0.90", 9000)
        val OLD = literal("10.0.0.1", 4001)
        val THIRD = literal("10.0.0.2", 4002)
        val PREFERRED = literal("10.0.0.3", 4003)
    }
}

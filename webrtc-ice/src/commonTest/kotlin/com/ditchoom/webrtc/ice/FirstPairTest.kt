package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.StunRetransmitPolicy
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Which pair carries data before one is nominated, to the millisecond. No nomination arrives here, the way is 10 ms long, and a pair is checked every
 * 50 ms.
 */
class FirstPairTest {
    private val a1 = literal("10.0.0.1", 4000)
    private val a2 = literal("10.0.1.1", 4001)
    private val b1 = literal("10.0.0.2", 5000)
    private val b2 = literal("10.0.1.2", 5001)
    private lateinit var two: TwoAgents

    /** An address reaches only the one of its own network. */
    private fun apart(
        from: TransportAddress,
        to: TransportAddress,
    ) = setOf(from, to) == setOf(a1, b1) || setOf(from, to) == setOf(a2, b2)

    private fun agents(
        config: IceConfig = IceConfig(),
        aliceIs: IceRole = IceRole.Controlling,
    ) = TwoAgents(10.milliseconds, config, aliceIs, arrives = ::apart).also {
        it.losesNominations = true
        two = it
    }

    @AfterTest
    fun close() = two.close()

    private fun IceAgent.dataGoesTo(): TransportAddress? = (carrier() as? DataCarrier.Riding)?.path?.to

    /** Every change of where the data of Alice goes until [millis], with its time. */
    private fun changes(millis: Int): List<Pair<Long, TransportAddress?>> {
        val seen = arrayListOf<Pair<Long, TransportAddress?>>(0L to null)
        for (at in 0..millis) {
            two.run(at.milliseconds - two.elapsed) { false }
            val now = two.alice.dataGoesTo()
            if (now != seen.last().second) seen += at.toLong() to now
        }
        return seen
    }

    private fun hosts(vararg at: TransportAddress) = at.map(IceCandidate::host)

    /** Its check for the nomination goes out at 20, 120 and 320 ms and has failed 400 ms later; the other pair answered long before. */
    @Test
    fun whenTheFirstPairFailsTheNextOneThatAnsweredCarries() {
        agents(IceConfig(checkPolicy = StunRetransmitPolicy(rto = 100.milliseconds, maxTransmissions = 3, finalWaitRtoMultiple = 4)))
        two.signal(hosts(a1, a2), hosts(b1, b2))
        val seen = changes(1_000)
        assertEquals(listOf(null, b1, b2), seen.take(3).map { it.second })
        assertEquals(listOf(0L, 20L, 720L), seen.take(3).map { it.first })
    }

    /** The peer that answered was another agent (RFC 9429 section 5.10). */
    @Test
    fun otherCredentialsOfThePeerEndTheFirstPair() {
        agents()
        two.signal(hosts(a1), hosts(b1))
        assertTrue(two.run(1.seconds) { two.alice.dataGoesTo() == b1 })
        two.handle(two.alice, IceEvent.SetRemoteCredentials(IceCredentials(Ufrag("another1"), IcePassword("another-password-of-22"))))
        assertEquals(null, two.alice.dataGoesTo())
    }

    /** It is the oldest one that was learned, and carries data: another one makes room. */
    @Test
    fun theFirstPairIsNotTheOneThatMakesRoom() {
        agents(aliceIs = IceRole.Controlled)
        // Bob's address is not signalled, so Alice learns it from his check.
        two.handle(two.alice, IceEvent.SetRemoteCredentials(two.bob.localCredentials))
        two.handle(two.bob, IceEvent.SetRemoteCredentials(two.alice.localCredentials))
        two.handle(two.alice, IceEvent.AddLocalCandidate(IceCandidate.host(a1)))
        two.handle(two.bob, IceEvent.AddLocalCandidate(IceCandidate.host(b1)))
        two.handle(two.bob, IceEvent.AddRemoteCandidate(IceCandidate.host(a1)))
        val checks = ArrayList<ReadBuffer>()
        two.watches = { from, message, data -> if (from == b1 && message.messageType.stunClass == StunClass.Request) checks += data }
        assertTrue(two.run(1.seconds) { two.alice.dataGoesTo() == b1 })
        val elsewhere = (1..150).map { literal("192.0.2.7", it) }
        for (source in elsewhere) two.handle(two.alice, IceEvent.DatagramReceived(a1, source, checks.first().slice()))
        assertTrue(two.alice.isPeerAddress(elsewhere.last()) && !two.alice.isPeerAddress(elsewhere.first()), "some have made room")
        val seen =
            (1..100).map {
                two.run(1.milliseconds) { false }
                two.alice.dataGoesTo()
            }
        assertEquals(listOf(b1), seen.distinct())
    }

    /** RFC 7675 section 5.1: what may be sent without a further answer ends with the time of a consent, also where the nomination has longer. */
    @Test
    fun dataStopsWhenThePairHasNotAnsweredForTheTimeOfAConsent() {
        agents(IceConfig(consentTimeout = 5.seconds, establishmentTimeout = 60.seconds))
        two.signal(hosts(a1), hosts(b1))
        assertEquals(listOf(0L to null, 20L to b1, 5_020L to null), changes(6_000))
    }

    /** The answer to the nomination is an error: the pair is not valid any more, and no timer is waited for. */
    @Test
    fun aPairWhoseNominationIsRefusedCarriesNoMore() {
        agents()
        two.signal(hosts(a1, a2), hosts(b1, b2)) // the other pair has not been checked yet, so the agent has not failed
        var id: TransactionId? = null
        two.watches = { _, message, _ -> if (message.attributes.any { it.type == IceAttributes.USE_CANDIDATE }) id = message.transactionId }
        assertTrue(two.run(1.seconds) { id != null })
        assertEquals(b1, two.alice.dataGoesTo())
        val refusal =
            StunMessageBuilder
                .of(StunClass.ErrorResponse, StunMethod.Binding, checkNotNull(id))
                .add(RawAttribute.ofErrorCode(StunErrorCode(400, "no")))
                .addMessageIntegrity(utf8Buffer(two.bob.localCredentials.password.value))
                .addFingerprint()
                .encode()
        two.handle(two.alice, IceEvent.DatagramReceived(a1, b1, refusal))
        assertEquals(null, two.alice.dataGoesTo())
    }

    @Test
    fun withTheEndOfThePairItsDataEnds() {
        agents()
        two.signal(hosts(a1, a2), hosts(b1, b2))
        assertTrue(two.run(1.seconds) { two.alice.dataGoesTo() == b1 })
        two.run(100.milliseconds) { false }
        two.handle(two.alice, IceEvent.LocalEndsFreed(setOf(a2)))
        assertEquals(b2, two.alice.dataGoesTo())
        two.handle(two.alice, IceEvent.LocalEndsFreed(emptySet()))
        assertEquals(null, two.alice.dataGoesTo())
    }
}

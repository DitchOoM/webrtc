@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PassingLayer
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.EntropyRandom
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.StunRetransmitPolicy
import com.ditchoom.webrtc.stun.StunTransaction
import com.ditchoom.webrtc.stun.StunTransactionEvent
import com.ditchoom.webrtc.stun.StunTransactionOutput
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.asErrorCode
import com.ditchoom.webrtc.stun.asXorMappedAddress
import com.ditchoom.webrtc.stun.toInstant
import com.ditchoom.webrtc.stun.toNanos
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What came of one [ReflexiveMachine.ask]. */
internal sealed interface ReflexiveAnswer {
    public val local: PeerKey
    public val server: PeerKey

    /** The server saw [local]'s datagrams come from [mapped]. */
    public class Mapped(
        override val local: PeerKey,
        override val server: PeerKey,
        public val mapped: TransportAddress,
    ) : ReflexiveAnswer {
        /** Whether that is another address than the end's own. The first such answer is the last one for its end. */
        public val isTranslated: Boolean get() = mapped != local.toTransportAddress()
    }

    public class Missing(
        override val local: PeerKey,
        override val server: PeerKey,
        public val why: ReflexiveFailure,
    ) : ReflexiveAnswer
}

/**
 * Asks STUN servers which address the network gives a local end (RFC 8445 section 5.1.1.2), over the same end the layer above uses:
 * a pass-through layer. It keeps back only the answers to its own questions, told by the server's address, the end and the
 * transaction id; every other datagram, every write and every refusal passes untouched.
 *
 * Questions begin [space] apart, as checks do (RFC 8445 section 14.2): a home router makes a mapping for each, and a burst of them is lost. Every end
 * has asked its first server before any asks its second, and an end that has its answer asks no further.
 */
internal class ReflexiveMachine internal constructor(
    upper: DatagramMachine,
    private val factory: BufferFactory,
    private val random: Random,
    policy: StunRetransmitPolicy,
    private val space: Duration,
) : PassingLayer(upper) {
    /** As a check is repeated: an address that is learned late may be the only one the peer can reach. */
    private val policy = policy.withGapsUpTo(maxOf(IceConfig.LONGEST_GAP, policy.rto))

    public constructor(
        upper: DatagramMachine,
        factory: BufferFactory,
        policy: StunRetransmitPolicy = StunRetransmitPolicy(),
        space: Duration = IceConfig.PROPOSED_TA,
    ) : this(upper, factory, EntropyRandom(), policy, space)

    private class Question(
        val local: PeerKey,
        val server: PeerKey,
        val id: TransactionId,
        val tx: StunTransaction,
    ) {
        var asked = false
    }

    private class Send(
        val question: Question,
        val request: ReadBuffer,
    )

    private val questions = ArrayList<Question>()
    private val sends = ArrayDeque<Send>()
    private val answers = ArrayDeque<ReflexiveAnswer>()

    /** When the next question may begin. */
    private var free = Instant.DISTANT_PAST

    /** Asks [server] at the next flush which address [local] has. Between turns, or before the flush that is to send it. */
    public fun ask(
        local: PeerKey,
        server: PeerKey,
    ) {
        val id = transactionId(random)
        val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, id, factory).addFingerprint().encode()
        questions += Question(local, server, id, StunTransaction(id, request, policy))
    }

    /** What [local] is seen as is known: no other server is asked for it any more. */
    private fun withdraw(local: PeerKey) {
        for (q in questions.filter { it.local == local }) {
            q.tx.abandon()
            questions.remove(q)
        }
    }

    /** Hands every answer since the last call to [sink], oldest first. */
    public fun drain(sink: (ReflexiveAnswer) -> Unit) {
        while (answers.isNotEmpty()) sink(answers.removeFirst())
    }

    /** Whether [drain] has something. */
    public val hasAnswers: Boolean get() = answers.isNotEmpty()

    /** Gives back what unanswered questions hold. Call once, after the host stopped calling. */
    public fun release() {
        for (q in questions) q.tx.abandon()
        questions.clear()
        while (sends.isNotEmpty()) sends.removeFirst().request.freeIfNeeded()
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val on = d.on
        val payload = d.payload
        if (questions.any { it.server == from && it.local == on } && consumed(from, on, payload, now)) return
        upper.onDatagram(d, now)
    }

    private fun consumed(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        now: Nanos,
    ): Boolean {
        val at = payload.position()
        val message = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message
        payload.position(at)
        if (message == null) return false
        try {
            val stunClass = message.messageType.stunClass
            if (stunClass != StunClass.SuccessResponse && stunClass != StunClass.ErrorResponse) return false
            val question = questions.firstOrNull { it.id == message.transactionId && it.server == from && it.local == on } ?: return false
            // Nothing but this tells a damaged answer from the server's: the question stays open.
            if (message.isDamaged()) return true
            question.tx.handle(StunTransactionEvent.ResponseReceived(message), now.toInstant())
            questions.remove(question)
            val answer =
                if (stunClass == StunClass.ErrorResponse) {
                    val error = message.firstOrNull(StunAttributeType.ErrorCode)?.asErrorCode() ?: StunErrorCode(0, "")
                    ReflexiveAnswer.Missing(on, from, ReflexiveFailure.Rejected(error))
                } else {
                    message
                        .firstOrNull(StunAttributeType.XorMappedAddress)
                        ?.asXorMappedAddress(message.transactionId)
                        ?.let { ReflexiveAnswer.Mapped(on, from, it) }
                        ?: ReflexiveAnswer.Missing(on, from, ReflexiveFailure.MalformedResponse)
                }
            answers += answer
            if (answer is ReflexiveAnswer.Mapped && answer.isTranslated) withdraw(on)
            return true
        } finally {
            message.release()
        }
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        // A refusal is a hint, and the question goes on being asked until its retransmissions run out. But a request that is too large is
        // too large every time.
        if (why is DatagramRefusal.PeerRefusal.TooLarge) {
            val asked = questions.filter { it.local == on && it.server == peer }
            for (q in asked) {
                q.tx.abandon()
                questions.remove(q)
                answers += ReflexiveAnswer.Missing(on, peer, ReflexiveFailure.Refused(why.asNetworkRefusal()))
            }
        }
        upper.onPeerRefused(peer, on, why, now)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        for (q in questions.filter { it.local == on }) {
            q.tx.abandon()
            questions.remove(q)
            answers += ReflexiveAnswer.Missing(on, q.server, ReflexiveFailure.EndLost)
        }
        val stranded = sends.filter { it.question.local == on }
        sends.removeAll(stranded)
        for (s in stranded) s.request.freeIfNeeded()
        upper.onLinkLost(on, why, now)
    }

    /** The next question of the end that has the fewest under way. */
    private fun nextToBegin(): Question? =
        questions.filter { !it.asked }.minByOrNull { next -> questions.count { it.asked && it.local == next.local } }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        var wake = upper.onFlush(out, now)
        if (questions.isEmpty() && sends.isEmpty()) return wake
        val instant = now.toInstant()
        val begins = nextToBegin()
        var i = 0
        while (i < questions.size) {
            val q = questions[i]
            val due = q.tx.nextDeadline()
            if (!q.asked && (q !== begins || instant < free)) {
                i++
                continue
            }
            val event =
                when {
                    !q.asked -> StunTransactionEvent.Start.also { free = instant + space }
                    due != null && due <= instant -> StunTransactionEvent.TimerExpired
                    else -> null
                }
            q.asked = true
            var ended = false
            if (event != null) {
                for (o in q.tx.handle(event, instant)) {
                    when (o) {
                        is StunTransactionOutput.SendRequest -> sends += Send(q, o.datagram)
                        is StunTransactionOutput.Failed -> ended = true
                        is StunTransactionOutput.Completed -> Unit
                    }
                }
            }
            if (ended) {
                questions.removeAt(i)
                answers += ReflexiveAnswer.Missing(q.local, q.server, ReflexiveFailure.NoResponse)
            } else {
                q.tx.nextDeadline()?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
                i++
            }
        }
        if (questions.any { !it.asked }) wake = wake.earlier(DatagramWake.at(free.toNanos()))
        repeat(sends.size) {
            val s = sends.removeFirst()
            when {
                s.question !in questions -> s.request.freeIfNeeded()
                out.put(s.question.server, s.question.local, s.request) == Put.Full -> sends.addLast(s)
                else -> s.request.freeIfNeeded() // put copied it into the host's block
            }
        }
        return wake
    }
}

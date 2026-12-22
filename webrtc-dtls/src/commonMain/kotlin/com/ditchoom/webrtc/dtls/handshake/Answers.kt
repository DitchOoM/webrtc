@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.Heard
import com.ditchoom.webrtc.dtls.wire.Said
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * A server until its peer has proven who it is. Each different ClientHello has a handshake of its own, and the first one that completes is the
 * one. One that ends takes none of the others with it.
 */
internal class Answers(
    factory: BufferFactory,
    private val newHandshake: (offersDtls13: Boolean, Trials) -> DtlsHandshakeFsm,
) : ClearTextMessages.User {
    private class Answer(
        val hello: Said,
        val fsm: DtlsHandshakeFsm,
        val since: Int,
    )

    sealed interface Result {
        class Waiting(
            val records: List<ReadBuffer>,
        ) : Result

        class Proven(
            val by: DtlsHandshakeFsm,
            val step: DtlsStep,
        ) : Result

        /** There is no handshake with this peer. */
        class Hopeless(
            val why: DtlsFailureReason,
        ) : Result
    }

    private val trials = Trials()
    private val evidence = Evidence(trials)
    private val gate = ClientHelloGate(factory, this, trials)

    private val answers = ArrayList<Answer>(1)
    private val refused = HashMap<Said, RefusedOnce>()

    /** The one the peer speaks for. Only its flight is repeated, and it is the first to get a datagram, before there is no work left. */
    private val likeliest: Answer? get() = answers.maxWithOrNull { a, b -> evidence.compare(a.hello, b.hello) }

    fun onDatagram(
        datagram: ReadBuffer,
        now: Instant,
    ): Result {
        val records = ArrayList<ReadBuffer>()
        for (answer in answers.sortedWith { a, b -> evidence.compare(b.hello, a.hello) }) {
            val step = answer.fsm.onDatagram(datagram, now)
            records += step.records
            when (answer.fsm.standing) {
                is DtlsHandshakeFsm.Standing.Unproven -> Unit
                DtlsHandshakeFsm.Standing.Proven -> {
                    answers -= answer
                    close()
                    return Result.Proven(answer.fsm, DtlsStep(records, step.applicationData, step.state))
                }
                DtlsHandshakeFsm.Standing.Over -> {
                    answers -= answer
                    answer.fsm.close()
                    val state = step.state
                    if (answers.isEmpty() && gate.size == 1) {
                        return Result.Hopeless((state as? DtlsState.Failed)?.reason ?: DtlsFailureReason.HandshakeFailure)
                    }
                }
            }
        }
        var result: Result = Result.Waiting(records)
        gate.offer(datagram, now) { heard ->
            when (heard) {
                Heard.Nothing -> Unit
                is Heard.ForTheFirstTime -> records += answer(heard.said, now)
                is Heard.Again -> {
                    val refusal = refused[heard.said]
                    when {
                        answers.any { it.hello === heard.said } -> Unit
                        refusal == null -> records += answer(heard.said, now)
                        refusal.isFinal(heard.said, isAllThePeerSays = gate.size == 1, ownRepetitions = 0, repetitionsNeeded = 0) ->
                            result = Result.Hopeless(refusal.why)
                    }
                }
            }
        }
        return result
    }

    /** Gives [hello] to a handshake of its own. */
    private fun answer(
        hello: Said,
        now: Instant,
    ): List<ReadBuffer> {
        val fsm = newHandshake(gate.kindOf(hello.message) == HelloKind.OffersDtls13, trials)
        val records = ArrayList(fsm.start(now).records) // none: a server answers
        val record = gate.recordOf(hello.message, hello.last)
        try {
            records += fsm.onDatagram(record, now).records
        } finally {
            record.freeIfNeeded()
        }
        if (records.isEmpty()) {
            (fsm.lastRefusal as? Refusal.Because)?.let { refused[hello] = RefusedOnce(it.why, ownRepetitions = 0) }
            fsm.close()
        } else {
            answers += Answer(hello, fsm, since = trials.rounds)
        }
        return records
    }

    val lastRefusal: Refusal
        get() =
            likeliest?.fsm?.lastRefusal
                ?: refused.values.firstOrNull()?.let { Refusal.Because(it.why) }
                ?: Refusal.None

    fun pathMeasured(roundTrip: Duration) {
        for (answer in answers) answer.fsm.pathMeasured(roundTrip)
    }

    fun onTimeout(now: Instant): DtlsStep = likeliest?.fsm?.onTimeout(now) ?: DtlsStep(emptyList(), emptyList(), DtlsState.Handshaking)

    fun nextDeadline(now: Instant): Instant? = likeliest?.fsm?.nextDeadline(now)

    override val order: Comparator<Said> get() = evidence

    /** The peer may be content with an answer and never say its hello again, and nothing has to go for one that there is no work for. */
    override fun mustStay(said: Said): Boolean =
        !trials.hasOperations(Trials.OPERATIONS_OF_AN_ANSWER) ||
            answers.any { it.hello === said && (it.fsm.hasOpenedKeys || it.since == trials.rounds) }

    override fun giveUp(said: Said) {
        refused -= said
        val answer = answers.firstOrNull { it.hello === said } ?: return
        answers -= answer
        answer.fsm.close()
    }

    fun close() {
        gate.close()
        for (answer in answers) answer.fsm.close()
        answers.clear()
    }
}

internal val DtlsHandshakeFsm.lastRefusal: Refusal
    get() =
        when (val s = standing) {
            is DtlsHandshakeFsm.Standing.Unproven -> s.lastRefusal
            DtlsHandshakeFsm.Standing.Proven, DtlsHandshakeFsm.Standing.Over -> Refusal.None
        }

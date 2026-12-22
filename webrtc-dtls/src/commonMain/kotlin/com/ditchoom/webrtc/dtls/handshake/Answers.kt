@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.wire.Arrival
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

    private val gate = ClientHelloGate(factory, this)
    private val trials = Trials()

    /** The last one is to the hello the peer sent last, and only its flight is repeated. */
    private val answers = ArrayList<Answer>(1)
    private val refused = HashMap<Said, RefusedOnce>()

    fun onDatagram(
        datagram: ReadBuffer,
        now: Instant,
    ): Result {
        val records = ArrayList<ReadBuffer>()
        for (answer in answers.toList()) {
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
                is Heard.ForTheFirstTime -> records += answer(heard.said, listOf(heard.said.first), now)
                is Heard.Again -> {
                    val refusal = refused[heard.said]
                    val answered = answers.firstOrNull { it.hello === heard.said }
                    when {
                        answered != null -> {
                            answers -= answered
                            answers += answered
                        }
                        refusal == null -> records += answer(heard.said, listOf(heard.said.first, heard.said.last), now)
                        gate.size == 1 && refusal.isConfirmedBy(heard.said) -> result = Result.Hopeless(refusal.why)
                    }
                }
            }
        }
        return result
    }

    /** Gives [hello] to a handshake of its own, as often as it [came]. */
    private fun answer(
        hello: Said,
        came: List<Arrival>,
        now: Instant,
    ): List<ReadBuffer> {
        val fsm = newHandshake(gate.kindOf(hello.message) == HelloKind.OffersDtls13, trials)
        val records = ArrayList(fsm.start(now).records) // none: a server answers
        for (arrival in came) {
            val record = gate.recordOf(hello.message, arrival)
            try {
                records += fsm.onDatagram(record, now).records
            } finally {
                record.freeIfNeeded()
            }
        }
        if (records.isEmpty()) {
            (fsm.lastRefusal as? Refusal.Because)?.let { refused[hello] = RefusedOnce(it.why, repetitions = 0) }
            fsm.close()
        } else {
            answers += Answer(hello, fsm)
        }
        return records
    }

    val lastRefusal: Refusal
        get() =
            answers.lastOrNull()?.fsm?.lastRefusal
                ?: refused.values.firstOrNull()?.let { Refusal.Because(it.why) }
                ?: Refusal.None

    fun pathMeasured(roundTrip: Duration) {
        for (answer in answers) answer.fsm.pathMeasured(roundTrip)
    }

    fun onTimeout(now: Instant): DtlsStep =
        answers.lastOrNull()?.fsm?.onTimeout(now) ?: DtlsStep(emptyList(), emptyList(), DtlsState.Handshaking)

    fun nextDeadline(now: Instant): Instant? = answers.lastOrNull()?.fsm?.nextDeadline(now)

    override fun mustStay(said: Said): Boolean = answers.any { it.hello === said && it.fsm.hasOpenedKeys }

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

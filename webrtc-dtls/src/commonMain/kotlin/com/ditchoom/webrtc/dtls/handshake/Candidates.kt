@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.Heard
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What both sides have said on one way a handshake can have gone, and the number each one's next message has. */
internal class Conversation(
    val transcript: TranscriptHash,
    var ownNumber: Int = 0,
    var peerNumber: Int = 0,
) {
    fun fork() = Conversation(transcript.fork(), ownNumber, peerNumber)

    fun heard(message: HandshakeMessage) {
        transcript.append(message)
        peerNumber = message.messageSeq + 1
    }

    fun close() = transcript.close()
}

/** What a candidate is waiting for, with the memory and keys it has for that. */
internal interface CandidateStep {
    fun release() = Unit
}

/**
 * One way the clear-text part of a handshake can have gone. It owns its [conversation] and its [step], so another candidate can begin at the
 * same place with another message. The [flight] is what we said last; it is the handshake's to free.
 */
internal class Candidate<S : CandidateStep, F>(
    val conversation: Conversation,
    val step: S,
    val flight: F,
    private val origin: Origin<S, F>,
) {
    sealed interface Origin<out S, out F> {
        data object Beginning : Origin<Nothing, Nothing>

        class Took<S : CandidateStep, F>(
            val message: HandshakeMessage,
            val from: Candidate<S, F>,
        ) : Origin<S, F>
    }

    /** Whether it rests on [message]. */
    fun took(message: HandshakeMessage): Boolean =
        when (val origin = origin) {
            Origin.Beginning -> false
            is Origin.Took -> origin.message === message || origin.from.took(message)
        }

    /** What we said on the way here, oldest first. */
    fun flights(): List<F> {
        val before =
            when (val origin = origin) {
                Origin.Beginning -> emptyList()
                is Origin.Took -> origin.from.flights()
            }
        return if (before.lastOrNull() === flight) before else before + flight
    }

    fun release() {
        conversation.close()
        step.release()
    }
}

/** Why the last message was refused, if none was taken since. */
internal sealed interface Refusal {
    data object None : Refusal

    class Because(
        val why: DtlsFailureReason,
    ) : Refusal
}

/** What a refusal says about the peer. */
internal enum class RestsOn {
    /** A cipher, version, group, share or certificate that this side cannot use, whatever was said before. */
    TheMessage,

    /** It does not go with what came before it, which may be what was damaged. */
    WhatCameBefore,
}

/**
 * What one handshake, with all the hellos it may have begun with, may cost before the peer has proven anything: [PER_HANDSHAKE] trials of a
 * message on a candidate, and in them [KEY_OPERATIONS] operations with a public or private key (making a pair, reading one from a certificate, agreeing, signing, verifying). An
 * ordinary handshake has four to six of those.
 */
internal class Trials(
    private var left: Int = PER_HANDSHAKE,
    private var operations: Int = KEY_OPERATIONS,
) {
    fun takeOne(): Boolean = (left > 0).also { if (it) left-- }

    fun takeOperations(count: Int): Boolean = (operations >= count).also { if (it) operations -= count }

    companion object {
        const val PER_HANDSHAKE = 32
        const val KEY_OPERATIONS = 12
    }
}

/** When and in which record a message came. */
internal class Arrival(
    val record: Long,
    val at: Instant,
)

/**
 * A message that was refused for what it says, when it came [first]. Damage does not repeat, so the same content in another record is the peer's
 * own repetition. It has to come [RetransmitTimer.FIRST] after the first one: records are quickly made up, and in that time the peer's true
 * message can arrive.
 */
internal class RefusedOnce(
    val why: DtlsFailureReason,
    private val first: Arrival,
) {
    fun isConfirmedBy(again: Arrival): Boolean = again.record != first.record && again.at - first.at >= RetransmitTimer.FIRST
}

/** What became of a message that a candidate was given. */
internal sealed interface Reaction<out S : CandidateStep, out F> {
    /** It fits, and [next] is the candidate that took it. */
    class Taken<S : CandidateStep, F>(
        val next: Candidate<S, F>,
    ) : Reaction<S, F>

    /** It cannot belong to this candidate, which goes on waiting. */
    class Refused(
        val why: DtlsFailureReason,
        val restsOn: RestsOn,
    ) : Reaction<Nothing, Nothing>

    /** The work this handshake may cost before the peer has proven anything is used up. */
    data object OutOfWork : Reaction<Nothing, Nothing>

    /** It proves that all the candidate has heard is what the peer said, so there is nothing left to choose. */
    class Proves(
        val certificate: ProvenCertificate,
    ) : Reaction<Nothing, Nothing>
}

/**
 * The part of a handshake that is said in clear text (RFC 6347 section 4.1.2.7, RFC 9147 sections 4.5.2 and 5.2). A copy that was damaged on
 * the way can come before the message itself and look like it, and nothing tells them apart until the peer proves what it said, with a signature
 * over all of it or a record its keys open. Until then each different message starts a [Candidate] of its own beside the others. The peer
 * repeats its flight, so the right message comes and its candidate is the one that gets there.
 *
 * All of it is bounded, because nothing here is authenticated: [ClearTextMessages] what is kept, [MAX_CANDIDATES] the ways that are open,
 * and [Trials] how often a message is tried on one, and what that may cost.
 */
internal class Candidates<S : CandidateStep, F>(
    first: Candidate<S, F>,
    private val messages: ClearTextMessages,
    private val trials: Trials,
    /**
     * Whether the peer may still be answering a damaged copy of what we said. A client's hello can have lost its offer on the way, and the server then
     * repeats an answer that does not fit until an intact hello reaches it. So a client looks at its own repetitions first: two of them.
     * When both are lost as well, the handshake ends although a third would have mended it.
     */
    private val mayAnswerDamage: () -> Boolean,
) {
    private val open = arrayListOf(first)
    private val refused = HashMap<HandshakeMessage, RefusedOnce>()

    val all: List<Candidate<S, F>> get() = open

    /**
     * What to send again after [repetitions] in vain. An answer that nothing proves can be one to a damaged copy of an earlier flight, and then the peer
     * waits for that one, so from the second time on it is all we have said.
     */
    fun toRepeat(repetitions: Int): List<F> = if (repetitions == 0) listOf(likeliest.flight) else likeliest.flights()

    /** The one the peer spoke for last. Only its flight is repeated. */
    var likeliest: Candidate<S, F> = first
        private set

    /** Why the last message was refused, if none was taken since. */
    var lastRefusal: Refusal = Refusal.None
        private set

    /** Whether something came of a fragment. */
    sealed interface Outcome<out S : CandidateStep, out F> {
        data object NothingNew : Outcome<Nothing, Nothing>

        data object Advanced : Outcome<Nothing, Nothing>

        /** The peer has said again what cannot be used, and nothing else: there is no handshake with it. */
        class Hopeless(
            val why: DtlsFailureReason,
        ) : Outcome<Nothing, Nothing>

        /** [right] is the way it went. */
        class Proven<S : CandidateStep, F>(
            val right: Candidate<S, F>,
            val certificate: ProvenCertificate,
        ) : Outcome<S, F>
    }

    /** Takes a fragment. [react] gives a message to a candidate, and keeps nothing of the message that it has not copied. */
    fun offer(
        fragment: HandshakeFragment,
        arrival: Arrival,
        react: (Candidate<S, F>, HandshakeMessage) -> Reaction<S, F>,
    ): Outcome<S, F> =
        when (val heard = messages.offer(fragment)) {
            Heard.Nothing -> Outcome.NothingNew
            is Heard.Again -> again(heard.message, arrival)
            is Heard.ForTheFirstTime -> {
                val message = heard.message
                explore(open.filter { it.conversation.peerNumber == message.messageSeq }.map { it to message }, arrival, react)
            }
        }

    private fun again(
        message: HandshakeMessage,
        arrival: Arrival,
    ): Outcome<S, F> {
        prefer(message)
        val refusal = refused[message] ?: return Outcome.NothingNew
        val isAllThePeerSays = messages.numbered(message.messageSeq).size == 1 && open.none { it.took(message) }
        return if (isAllThePeerSays && refusal.isConfirmedBy(arrival) && !mayAnswerDamage()) {
            Outcome.Hopeless(refusal.why)
        } else {
            Outcome.NothingNew
        }
    }

    private fun prefer(message: HandshakeMessage) {
        if (!likeliest.took(message)) open.lastOrNull { it.took(message) }?.let { likeliest = it }
    }

    private fun explore(
        pairs: List<Pair<Candidate<S, F>, HandshakeMessage>>,
        arrival: Arrival,
        react: (Candidate<S, F>, HandshakeMessage) -> Reaction<S, F>,
    ): Outcome<S, F> {
        val untried = ArrayDeque(pairs)
        var outcome: Outcome<S, F> = Outcome.NothingNew
        while (untried.isNotEmpty() && open.size < MAX_CANDIDATES && trials.takeOne()) {
            val (candidate, message) = untried.removeFirst()
            when (val reaction = react(candidate, message)) {
                is Reaction.Refused -> {
                    lastRefusal = Refusal.Because(reaction.why)
                    if (reaction.restsOn == RestsOn.TheMessage && message !in refused) refused[message] = RefusedOnce(reaction.why, arrival)
                }
                Reaction.OutOfWork -> Unit
                is Reaction.Proves -> return Outcome.Proven(candidate, reaction.certificate)
                is Reaction.Taken -> {
                    val next = reaction.next
                    open += next
                    likeliest = next
                    lastRefusal = Refusal.None
                    outcome = Outcome.Advanced
                    // What it waits for may have come already.
                    for (early in messages.numbered(next.conversation.peerNumber)) untried += next to early
                }
            }
        }
        return outcome
    }

    /** [right] is the way it went: the others are given up, and what [right] owns is the receiver's. */
    fun settleOn(right: Candidate<S, F>): Candidate<S, F> {
        for (candidate in open) if (candidate !== right) candidate.release()
        open.clear()
        messages.close()
        return right
    }

    fun close() {
        for (candidate in open) candidate.release()
        open.clear()
        messages.close()
    }

    companion object {
        const val MAX_CANDIDATES = 32
    }
}

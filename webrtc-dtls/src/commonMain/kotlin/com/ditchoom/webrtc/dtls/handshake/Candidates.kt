package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.Heard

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

/** How often a message may still be tried on a candidate, in one handshake and with all the hellos it may have begun with. */
internal class Trials(
    private var left: Int = PER_HANDSHAKE,
) {
    fun takeOne(): Boolean = (left > 0).also { if (it) left-- }

    companion object {
        const val PER_HANDSHAKE = 96
    }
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
    ) : Reaction<Nothing, Nothing>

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
 * and [Trials] how often a message is tried on one, which is what costs a signature or a key agreement.
 */
internal class Candidates<S : CandidateStep, F>(
    first: Candidate<S, F>,
    private val messages: ClearTextMessages,
    private val trials: Trials,
) {
    private val open = arrayListOf(first)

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

        /** [right] is the way it went. */
        class Proven<S : CandidateStep, F>(
            val right: Candidate<S, F>,
            val certificate: ProvenCertificate,
        ) : Outcome<S, F>
    }

    /** Takes a fragment. [react] gives a message to a candidate, and keeps nothing of the message that it has not copied. */
    fun offer(
        fragment: HandshakeFragment,
        react: (Candidate<S, F>, HandshakeMessage) -> Reaction<S, F>,
    ): Outcome<S, F> =
        when (val heard = messages.offer(fragment)) {
            Heard.Nothing -> Outcome.NothingNew
            is Heard.Again -> Outcome.NothingNew.also { prefer(heard.message) }
            is Heard.ForTheFirstTime -> {
                val message = heard.message
                explore(open.filter { it.conversation.peerNumber == message.messageSeq }.map { it to message }, react)
            }
        }

    private fun prefer(message: HandshakeMessage) {
        if (!likeliest.took(message)) open.lastOrNull { it.took(message) }?.let { likeliest = it }
    }

    private fun explore(
        pairs: List<Pair<Candidate<S, F>, HandshakeMessage>>,
        react: (Candidate<S, F>, HandshakeMessage) -> Reaction<S, F>,
    ): Outcome<S, F> {
        val untried = ArrayDeque(pairs)
        var outcome: Outcome<S, F> = Outcome.NothingNew
        while (untried.isNotEmpty() && open.size < MAX_CANDIDATES && trials.takeOne()) {
            val (candidate, message) = untried.removeFirst()
            when (val reaction = react(candidate, message)) {
                is Reaction.Refused -> lastRefusal = Refusal.Because(reaction.why)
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
        /**
         * Room for a DTLS 1.2 client whose every message of the server came damaged first, from a server to which every message of ours did: four
         * hellos, two of each message after them.
         */
        const val MAX_CANDIDATES = 64
    }
}

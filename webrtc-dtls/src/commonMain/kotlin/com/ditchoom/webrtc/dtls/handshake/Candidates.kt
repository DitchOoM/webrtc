package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.wire.Arrival
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.Heard
import com.ditchoom.webrtc.dtls.wire.Said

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
 * One way the clear-text part of a handshake can have gone. It owns its [step], and what it added to the [conversation] of the one it came from,
 * so it goes together with those that came from it. The [flight] is what we said last; it is the handshake's to free.
 */
internal class Candidate<S : CandidateStep, F>(
    val conversation: Conversation,
    val step: S,
    val flight: F,
    val origin: Origin<S, F>,
) {
    sealed interface Origin<out S, out F> {
        data object Beginning : Origin<Nothing, Nothing>

        class Took<S : CandidateStep, F>(
            val said: Said,
            val from: Candidate<S, F>,
        ) : Origin<S, F>
    }

    /** What was tried here already. */
    val tried = HashSet<Said>()

    /** This one and those it came from. */
    val path: Sequence<Candidate<S, F>> = generateSequence(this) { (it.origin as? Origin.Took)?.from }

    /** What it rests on, the latest first. */
    val said: Sequence<Said> get() = path.mapNotNull { (it.origin as? Origin.Took)?.said }

    /** What we said on the way here, oldest first. */
    fun flights(): List<F> =
        path
            .map { it.flight }
            .distinct()
            .toList()
            .reversed()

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
 * What one handshake, with all the hellos it may have begun with, may cost before the peer has proven anything: trials of a message on a candidate,
 * and in them operations with a public or private key (making a pair, agreeing, signing, verifying), of which an ordinary handshake has
 * four or five. Half of both is kept for what the peer has said twice, so that a burst of damage or of somebody else's datagrams does not use up what the
 * true messages need.
 */
internal class Trials {
    private var trials = TRIALS
    private var operations = KEY_OPERATIONS
    private var reserve = Reserve.Kept

    private enum class Reserve { Kept, Open }

    /** Whether another message may be tried; [repeated] when the peer has said it and all before it twice. */
    fun begin(repeated: Boolean): Boolean {
        reserve = if (repeated) Reserve.Open else Reserve.Kept
        return take(1, trials, TRIALS) { trials = it }
    }

    /** Whether the message that is being tried may cost [count] operations more. */
    fun operations(count: Int): Boolean = take(count, operations, KEY_OPERATIONS) { operations = it }

    private inline fun take(
        count: Int,
        left: Int,
        all: Int,
        set: (Int) -> Unit,
    ): Boolean {
        val untouched =
            when (reserve) {
                Reserve.Kept -> all / 2
                Reserve.Open -> 0
            }
        return (left - count >= untouched).also { if (it) set(left - count) }
    }

    companion object {
        const val TRIALS = 64
        const val KEY_OPERATIONS = 24
    }
}

/**
 * A message that was refused for what it says, after which we repeated ourselves [repetitions] times before now. Damage does not repeat, so the same content in another record
 * is the peer's own repetition. It has to come [RetransmitTimer.FIRST] after the first one: records are quickly made up, and in that time
 * the peer's true message can arrive.
 */
internal class RefusedOnce(
    val why: DtlsFailureReason,
    val repetitions: Int,
) {
    fun isConfirmedBy(said: Said): Boolean = said.isRepeated && said.last.at - said.first.at >= RetransmitTimer.FIRST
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

    /** There are no [Trials] left for it. */
    data object OutOfWork : Reaction<Nothing, Nothing>

    /** It proves that all the candidate has heard is what the peer said, so there is nothing left to choose. */
    class Proves(
        val certificate: ProvenCertificate,
        val keys: SessionKeys,
    ) : Reaction<Nothing, Nothing>
}

/**
 * The part of a handshake that is said in clear text (RFC 6347 section 4.1.2.7, RFC 9147 sections 4.5.2 and 5.2). A copy that was damaged on
 * the way can come before the message itself and look like it, and nothing tells them apart until the peer proves what it said, with a signature
 * over all of it or a record its keys open. Until then each different message starts a [Candidate] of its own beside the others. The peer
 * repeats its flight, so the right message comes and its candidate is the one that gets there.
 *
 * All of it is bounded, because nothing here is authenticated: [ClearTextMessages] what is kept, and [Trials] what may be done with it.
 */
internal class Candidates<S : CandidateStep, F>(
    first: Candidate<S, F>,
    private val messages: ClearTextMessages,
    private val trials: Trials,
    /** How often we have repeated ourselves. */
    private val ownRepetitions: () -> Int,
    /**
     * How often we have to do that before the peer's refused message counts. A client's hello can have lost its offer on the way, and the server then
     * repeats an answer that does not fit until an intact hello reaches it. So a client looks at its own repetitions first: two of them.
     * When both are lost as well, the handshake ends although a third would have mended it.
     */
    private val repetitionsNeeded: Int,
) : ClearTextMessages.User {
    private val open = arrayListOf(first)
    private val refused = HashMap<Said, RefusedOnce>()

    val all: List<Candidate<S, F>> get() = open

    /** The one the peer speaks for. Only its flight is repeated. */
    val likeliest: Candidate<S, F> get() = open.maxWith(::compareEvidence)

    /**
     * Two ways are compared where they part: for the message there that the peer has repeated, else for the one it said last. When one only goes on
     * where the other stops, it is the longer one.
     */
    private fun compareEvidence(
        one: Candidate<S, F>,
        other: Candidate<S, F>,
    ): Int {
        val a = one.said.toList().asReversed()
        val b = other.said.toList().asReversed()
        val parting = a.indices.firstOrNull { it >= b.size || a[it] !== b[it] } ?: return a.size - b.size
        if (parting >= b.size) return 1
        return compareValuesBy(a[parting], b[parting], { it.isRepeated }, { it.last.at }, { it.last.record })
    }

    /** Why the last message was refused, if none was taken since. */
    var lastRefusal: Refusal = Refusal.None
        private set

    /**
     * What to send again after [repetitions] in vain. An answer that nothing proves can be one to a damaged copy of an earlier flight, and then the peer
     * waits for that one, so from the second time on it is all we have said.
     */
    fun toRepeat(repetitions: Int): List<F> = if (repetitions == 0) listOf(likeliest.flight) else likeliest.flights()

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
            val by: Reaction.Proves,
        ) : Outcome<S, F>
    }

    /** Takes a fragment. [react] gives a message to a candidate, and keeps nothing of the message that it has not copied. */
    fun offer(
        fragment: HandshakeFragment,
        arrival: Arrival,
        react: (Candidate<S, F>, Said) -> Reaction<S, F>,
    ): Outcome<S, F> {
        when (val heard = messages.offer(fragment, arrival, this)) {
            Heard.Nothing -> return Outcome.NothingNew
            is Heard.ForTheFirstTime -> Unit
            is Heard.Again -> refused[heard.said]?.let { if (isHopeless(heard.said, it)) return Outcome.Hopeless(it.why) }
        }
        return explore(react)
    }

    /** [fragment] is only counted if the peer has said it before. */
    fun note(
        fragment: HandshakeFragment,
        arrival: Arrival,
    ) = messages.note(fragment, arrival)

    private fun isHopeless(
        said: Said,
        refusal: RefusedOnce,
    ): Boolean {
        val isAllThePeerSays = messages.numbered(said.message.messageSeq).size == 1 && open.none { said in it.said }
        return isAllThePeerSays && refusal.isConfirmedBy(said) && ownRepetitions() - refusal.repetitions >= repetitionsNeeded
    }

    private class Trial<S : CandidateStep, F>(
        val on: Candidate<S, F>,
        val said: Said,
    ) {
        /** How much of what this rests on the peer has said only once. */
        val saidOnce = (on.said + said).count { !it.isRepeated }
    }

    /** Damage does not repeat, so what the peer has said twice comes first. */
    private fun nextTrial(): Trial<S, F>? =
        open
            .flatMap { on -> messages.numbered(on.conversation.peerNumber).filter { it !in on.tried }.map { Trial(on, it) } }
            .minByOrNull { it.saidOnce }

    private fun explore(react: (Candidate<S, F>, Said) -> Reaction<S, F>): Outcome<S, F> {
        var outcome: Outcome<S, F> = Outcome.NothingNew
        while (true) {
            val trial = nextTrial() ?: return outcome
            if (!trials.begin(repeated = trial.saidOnce == 0)) return outcome
            when (val reaction = react(trial.on, trial.said)) {
                Reaction.OutOfWork -> return outcome
                is Reaction.Proves -> return Outcome.Proven(trial.on, reaction)
                is Reaction.Refused -> {
                    lastRefusal = Refusal.Because(reaction.why)
                    if (reaction.restsOn == RestsOn.TheMessage) refused.getOrPut(trial.said) { RefusedOnce(reaction.why, ownRepetitions()) }
                }
                is Reaction.Taken -> {
                    open += reaction.next
                    lastRefusal = Refusal.None
                    outcome = Outcome.Advanced
                }
            }
            trial.on.tried += trial.said
        }
    }

    override fun mustStay(said: Said) = false

    override fun giveUp(said: Said) {
        val going = open.filter { said in it.said }
        open -= going.toSet()
        for (candidate in going) candidate.release()
        for (candidate in open) candidate.tried -= said
        refused -= said
    }

    /** [right] is the way it went: the others are given up, and what [right] owns is the receiver's. */
    fun settleOn(right: Candidate<S, F>): Candidate<S, F> {
        for (ancestor in right.path.drop(1)) right.conversation.transcript.inherit(ancestor.conversation.transcript)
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
}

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

    /** What it rests on, in order. */
    val said: List<Said> = path.mapNotNull { (it.origin as? Origin.Took)?.said }.toList().asReversed()

    /** Whether we have answered the last of it with a flight. */
    val hasAnswered: Boolean get() = origin is Origin.Took && origin.from.flight !== flight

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

/**
 * Which of two contents of one message is more likely the peer's: the one it has repeated and still says, else the one it said last. Damage does not
 * repeat. This is the only place that judges that: what is tried next, which flight is repeated and what makes room all follow it.
 */
internal class Evidence(
    private val trials: Trials,
) : Comparator<Said> {
    override fun compare(
        a: Said,
        b: Said,
    ): Int = compareValuesBy(a, b, ::isStillRepeated, { it.last.at }, { it.last.record })

    /** Two firings of our timer without it, and the peer has gone over to something else. */
    private fun isStillRepeated(said: Said): Boolean = said.isRepeated && trials.rounds - said.last.round <= 2

    /** Whether the peer repeats another of [contents] and not this one, which is not worth any work then. */
    fun isOutdone(
        said: Said,
        contents: List<Said>,
    ): Boolean = !isStillRepeated(said) && contents.any(::isStillRepeated)

    /** Two ways are compared where they part. When one only goes on where the other stops, it is the better one. */
    fun compareWays(
        a: List<Said>,
        b: List<Said>,
    ): Int {
        val parting = a.indices.firstOrNull { it >= b.size || a[it] !== b[it] } ?: return a.size - b.size
        return if (parting >= b.size) 1 else compare(a[parting], b[parting])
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
        val restsOn: RestsOn,
    ) : Reaction<Nothing, Nothing>

    /** There are no [Trials] left for it. */
    data object OutOfWork : Reaction<Nothing, Nothing>

    /** There are none left for this kind of answer. It waits, and other messages do not. */
    data object Waits : Reaction<Nothing, Nothing>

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
 *
 * What remains: somebody who can send from the address the peer has proven to be its own, and keeps sending well-formed messages in the rhythm of the
 * peer's repetitions, can keep a handshake from finishing, as somebody can who drops its datagrams. Nothing in clear text tells the two
 * apart. When that stops, the peer gets through.
 */
internal class Candidates<S : CandidateStep, F>(
    first: Candidate<S, F>,
    private val messages: ClearTextMessages,
    private val trials: Trials,
    /** How often we have repeated ourselves. */
    private val ownRepetitions: () -> Int,
    /** See [RefusedOnce.isFinal]. */
    private val repetitionsNeeded: Int,
) : ClearTextMessages.User {
    private val open = arrayListOf(first)
    private val refused = HashMap<Said, RefusedOnce>()

    /** Refused for what they say, so that no repetition makes them worth more than another content. */
    private val useless = HashSet<Said>()
    private val evidence = Evidence(trials)

    /** The round in which we answered with a flight of this candidate. */
    private val answeredIn = HashMap<Candidate<S, F>, Int>()

    val all: List<Candidate<S, F>> get() = open

    /** The one the peer speaks for. Only its flight is repeated. */
    val likeliest: Candidate<S, F> get() = open.maxWith { a, b -> evidence.compareWays(a.said, b.said) }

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
            is Heard.Again -> refused[heard.said]?.let { if (isFinal(heard.said, it)) return Outcome.Hopeless(it.why) }
        }
        return explore(react)
    }

    /** [Trials] has got some work back: what waits for it goes on, the likeliest first. */
    fun goOn(react: (Candidate<S, F>, Said) -> Reaction<S, F>): Outcome<S, F> = explore(react)

    /** [fragment] is only counted if the peer has said it before. */
    fun note(
        fragment: HandshakeFragment,
        arrival: Arrival,
    ) = messages.note(fragment, arrival)

    private fun isFinal(
        said: Said,
        refusal: RefusedOnce,
    ): Boolean {
        val isAllThePeerSays = messages.numbered(said.message.messageSeq).size == 1 && open.none { said in it.said }
        return refusal.isFinal(said, isAllThePeerSays, ownRepetitions(), repetitionsNeeded)
    }

    private class Trial<S : CandidateStep, F>(
        val on: Candidate<S, F>,
        val said: Said,
    ) {
        val way = on.said + said
    }

    private fun nextTrial(waiting: Set<Said>): Trial<S, F>? =
        open
            .flatMap { on ->
                messages.numbered(on.conversation.peerNumber).filter { it !in on.tried && it !in waiting }.map { Trial(on, it) }
            }.filter { trial -> trial.way.none { evidence.isOutdone(it, messages.numbered(it.message.messageSeq) - useless) } }
            .maxWithOrNull { a, b -> evidence.compareWays(a.way, b.way) }

    private fun explore(react: (Candidate<S, F>, Said) -> Reaction<S, F>): Outcome<S, F> {
        var outcome: Outcome<S, F> = Outcome.NothingNew
        val waiting = HashSet<Said>()
        while (true) {
            val trial = nextTrial(waiting) ?: return outcome
            if (!trials.takeOne()) return outcome
            when (val reaction = react(trial.on, trial.said)) {
                Reaction.OutOfWork -> return outcome
                Reaction.Waits -> {
                    trials.giveOneBack()
                    waiting += trial.said
                    continue
                }
                is Reaction.Proves -> return Outcome.Proven(trial.on, reaction)
                is Reaction.Refused -> {
                    lastRefusal = Refusal.Because(reaction.why)
                    when (reaction.restsOn) {
                        RestsOn.TheMessage -> {
                            refused.getOrPut(trial.said) { RefusedOnce(reaction.why, ownRepetitions()) }
                            useless += trial.said
                        }
                        RestsOn.AnotherHandshake -> useless += trial.said
                        RestsOn.WhatCameBefore -> Unit
                    }
                }
                is Reaction.Taken -> {
                    open += reaction.next
                    if (reaction.next.hasAnswered) answeredIn[reaction.next] = trials.rounds
                    lastRefusal = Refusal.None
                    outcome = Outcome.Advanced
                }
            }
            trial.on.tried += trial.said
        }
    }

    /** What was refused for what it says makes room first, however often it comes. */
    override val order: Comparator<Said> = compareBy<Said> { it !in useless }.then(evidence)

    /** What we have just answered: the peer may be content with that and never say it again. After our next repetition it would have. */
    override fun mustStay(said: Said): Boolean = answeredIn.any { (way, round) -> round == trials.rounds && said in way.said }

    override fun giveUp(said: Said) {
        val going = open.filter { said in it.said }
        open -= going.toSet()
        answeredIn -= going.toSet()
        for (candidate in going) candidate.release()
        for (candidate in open) candidate.tried -= said
        refused -= said
        useless -= said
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

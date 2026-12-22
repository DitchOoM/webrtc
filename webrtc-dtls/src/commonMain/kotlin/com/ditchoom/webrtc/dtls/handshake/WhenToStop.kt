package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.wire.Said

/**
 * What one handshake, with all the hellos it may have begun with, may cost before the peer has proven anything: [TRIALS] trials of a message on a
 * candidate, and in them [KEY_OPERATIONS] operations with a public or private key (making a pair, agreeing, signing, verifying), of which an
 * ordinary handshake has four or five. Each time our own timer fires some come back, so the work for a while is bounded, and whoever
 * wants to keep the peer out has to keep sending.
 */
internal class Trials {
    private var trials = TRIALS
    private var operations = KEY_OPERATIONS

    private var cookieAnswers = COOKIE_ANSWERS

    /** For a hello with a server's cookie. It costs no key, so there is a count of its own, and it takes nothing from the proof of the peer. */
    fun takeCookieAnswer(): Boolean = (cookieAnswers > 0).also { if (it) cookieAnswers-- }

    /** How often our timer has fired: the clock of what is said here. */
    var rounds = 0
        private set

    fun timerFired() {
        rounds++
        cookieAnswers = minOf(cookieAnswers + 1, COOKIE_ANSWERS)
        trials = minOf(trials + TRIALS_BACK, TRIALS)
        operations = minOf(operations + OPERATIONS_BACK, KEY_OPERATIONS)
    }

    fun takeOne(): Boolean = (trials > 0).also { if (it) trials-- }

    /** Nothing was done with it. */
    fun giveOneBack() {
        trials++
    }

    fun hasOperations(count: Int): Boolean = operations >= count

    fun takeOperations(count: Int): Boolean = hasOperations(count).also { if (it) operations -= count }

    companion object {
        const val TRIALS = 64
        const val TRIALS_BACK = 4
        const val KEY_OPERATIONS = 24
        const val OPERATIONS_BACK = 2

        /** At once; one comes back each time our timer fires. */
        const val COOKIE_ANSWERS = 6

        /** What the most expensive answer to a ClientHello takes: a pair, an agreement, a signature. */
        const val OPERATIONS_OF_AN_ANSWER = 3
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

    /** It is for another handshake with the same peer ([EitherVersion]), and says nothing about this one. */
    AnotherHandshake,
}

/**
 * A message that was refused for what it says, when we had repeated ourselves [ownRepetitions] times. Damage does not repeat, so the same content
 * in another record is the peer's own repetition, and when it says nothing else there is no handshake with it. That repetition has to come
 * [RetransmitTimer.FIRST] after the first one: records are quickly made up, and in that time the peer's true message can arrive. Somebody who can
 * send from the peer's address, and does so twice before the peer has said anything, ends the handshake with it.
 */
internal class RefusedOnce(
    val why: DtlsFailureReason,
    private val ownRepetitions: Int,
) {
    /**
     * Whether [said] is final. [repetitionsNeeded] is how often we have to have repeated ourselves since: a client's hello can have lost its offer on
     * the way, and the server then repeats an answer that does not fit until an intact hello reaches it. So a client looks at two of its
     * own repetitions first. When both are lost as well, the handshake ends although a third would have mended it.
     */
    fun isFinal(
        said: Said,
        isAllThePeerSays: Boolean,
        ownRepetitions: Int,
        repetitionsNeeded: Int,
    ): Boolean =
        isAllThePeerSays &&
            said.isRepeated &&
            said.last.at - said.first.at >= RetransmitTimer.FIRST &&
            ownRepetitions - this.ownRepetitions >= repetitionsNeeded
}

/** Who tells [Trials] that a period is over: the only handshake with a peer, or what holds two of them, which are one client. */
internal enum class Rounds { CountedHere, CountedAbove }

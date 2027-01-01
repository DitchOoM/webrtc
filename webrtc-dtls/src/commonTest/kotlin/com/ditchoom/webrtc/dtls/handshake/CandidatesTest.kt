package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.LeakTrackingFactory
import com.ditchoom.webrtc.dtls.wire.Arrival
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.Said
import com.ditchoom.webrtc.dtls.wire.u8
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** The search over what a peer may have said, without a cipher: a step is the text of the way to it. Runs on every target. */
class CandidatesTest {
    private class Way(
        val text: String,
    ) : CandidateStep

    private val memory = LeakTrackingFactory()
    private val tried = ArrayList<String>()

    /** Which messages belong together: by default all of them. */
    private var fits: (way: String, said: Int) -> Boolean = { _, _ -> true }

    private var repeatedInVain = 0
    private var now = Instant.fromEpochSeconds(0)
    private var record = 0L
    private var restsOn = RestsOn.TheMessage

    private val trials = Trials()

    private val candidates =
        Candidates(
            Candidate<Way, String>(Conversation(TranscriptHash(memory)), Way(""), "", Candidate.Origin.Beginning),
            ClearTextMessages(memory) { it.length == 1 },
            trials,
            { repeatedInVain },
            repetitionsNeeded = 2,
        )

    private fun hear(
        number: Int,
        vararg says: Int,
    ): Candidates.Outcome<Way, String> {
        now += 1.milliseconds
        val body = memory.allocate(says.size.bytes, ByteOrder.BIG_ENDIAN)
        for (b in says) body.writeByte(b.toByte())
        body.resetForRead()
        return try {
            candidates.offer(
                HandshakeFragment(HandshakeType.Certificate, says.size, number, 0, says.size, body),
                Arrival(record++, now, trials.rounds),
                ::react,
            )
        } finally {
            body.freeNativeMemory()
        }
    }

    private fun react(
        at: Candidate<Way, String>,
        heard: Said,
    ): Reaction<Way, String> {
        val said = heard.message.body.u8(0)
        tried += "${at.step.text}+$said"
        if (!fits(at.step.text, said)) return Reaction.Refused(DtlsEnd.Failed.Peer.NotAgreed.NothingFits, restsOn)
        val way = at.step.text + said
        val conversation = at.conversation.fork().also { it.heard(heard.message) }
        return Reaction.Taken(Candidate(conversation, Way(way), "after $way", Candidate.Origin.Took(heard, at)))
    }

    private fun ways() = candidates.all.map { it.step.text }

    @Test
    fun aDifferentMessageWithTheSameNumberStartsAnotherWay() {
        hear(0, 1)
        hear(1, 5)
        hear(0, 2)
        assertEquals(listOf("", "1", "15", "2", "25"), ways(), "what came for number 1 counts on the new way too")
        assertEquals("after 25", candidates.likeliest.flight)
    }

    @Test
    fun whatDoesNotParseUsesUpNoNumber() {
        repeat(100) { assertIs<Candidates.Outcome.NothingNew>(hear(0, it, it)) }
        assertIs<Candidates.Outcome.Advanced>(hear(0, 1))
        assertEquals(listOf("", "1"), ways())
    }

    @Test
    fun whatIsRefusedLeavesItsReasonUntilSomethingFits() {
        fits = { _, said -> said != 7 }
        hear(0, 7)
        assertEquals(DtlsEnd.Failed.Peer.NotAgreed.NothingFits, assertIs<Refusal.Because>(candidates.lastRefusal).why)
        hear(0, 1)
        assertEquals(Refusal.None, candidates.lastRefusal)
    }

    /** All of it is needed: the message alone, a new record, a second later, two repetitions of ours since, and no other content. */
    @Test
    fun aRefusedMessageThatThePeerRepeatsEndsTheSearch() {
        fits = { _, _ -> false }
        repeatedInVain = 5
        hear(0, 7)
        repeatedInVain = 7
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7), "too soon")
        now += RetransmitTimer.FIRST
        repeatedInVain = 6
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7), "it may answer a damaged copy of ours")
        repeatedInVain = 7
        assertIs<Candidates.Outcome.Hopeless>(hear(0, 7))
        hear(0, 8)
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7), "not all it says")
    }

    @Test
    fun theNetworksCopyOfARecordIsNoRepetition() {
        fits = { _, _ -> false }
        hear(0, 7)
        repeatedInVain = 2
        now += RetransmitTimer.FIRST
        record = 0
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7))
    }

    @Test
    fun aRefusalThatRestsOnEarlierMessagesEndsNothing() {
        fits = { _, _ -> false }
        restsOn = RestsOn.WhatCameBefore
        repeatedInVain = 2
        hear(0, 7)
        now += RetransmitTimer.FIRST * 3
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7))
    }

    /** The peer repeats itself, a damaged copy does not come twice. */
    @Test
    fun theOneThePeerSpeaksForLastIsTheLikeliest() {
        hear(0, 1)
        hear(0, 2)
        assertEquals("after 2", candidates.likeliest.flight)
        hear(0, 1)
        assertEquals("after 1", candidates.likeliest.flight)
        hear(1, 5) // on both ways
        hear(0, 2)
        assertEquals("after 25", candidates.likeliest.flight)
        assertEquals(listOf("after 25"), candidates.toRepeat(repetitions = 0))
        assertEquals(listOf("", "after 2", "after 25"), candidates.toRepeat(repetitions = 1))
    }

    @Test
    fun theWorkIsLimitedAndComesBackWithOurTimer() {
        // 200 words are three times as many as there are trials; 800 were as many as a slow runner could do in forty seconds.
        for (number in 0..7) for (says in 0..24) hear(number, says)
        assertEquals(Trials.TRIALS, tried.size)
        hear(0, 200)
        assertEquals(Trials.TRIALS, tried.size)
        trials.timerFired()
        for (number in 0..7) for (says in 0..24) hear(number, says)
        assertEquals(Trials.TRIALS + Trials.TRIALS_BACK, tried.size)
    }

    /** What is tried next, which flight is repeated and what gives way: one question, one answer. */
    @Test
    fun whatIsLikeliestIsTheLastToGiveWay() {
        for (says in 1..8) hear(0, says)
        hear(0, 2)
        trials.timerFired()
        assertEquals("after 2", candidates.likeliest.flight)
        for (says in 11..17) hear(0, says)
        assertEquals("after 2", candidates.likeliest.flight, "${ways()}")
        repeat(3) { trials.timerFired() }
        for (says in 21..28) hear(0, says)
        assertTrue("2" !in ways(), "the peer has gone over to something else: ${ways()}")
    }

    /** The peer may be content with our answer, so nothing it rests on goes before we would have repeated it. */
    @Test
    fun whatWeHaveJustAnsweredStays() {
        for (says in 1..8) hear(0, says)
        hear(0, 9)
        assertEquals((1..8).map { "$it" }, ways().drop(1), "the newcomer finds no room")
        trials.timerFired()
        hear(0, 9)
        assertEquals((2..9).map { "$it" }, ways().drop(1))
    }

    @Test
    fun theMemoryOfTheOtherWaysComesBack() {
        for (says in 1..3) hear(0, says)
        val right = candidates.settleOn(candidates.all.single { it.step.text == "2" })
        assertTrue(candidates.all.isEmpty())
        right.release()
        memory.assertNoLeaks("three ways of which one was right")
        memory.assertPoolDrained("three ways of which one was right")
    }
}

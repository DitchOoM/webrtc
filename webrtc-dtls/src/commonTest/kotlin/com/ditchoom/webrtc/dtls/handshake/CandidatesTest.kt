package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.LeakTrackingFactory
import com.ditchoom.webrtc.dtls.wire.ClearTextMessages
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.u8
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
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

    private val candidates =
        Candidates(
            Candidate<Way, String>(Conversation(TranscriptHash(memory)), Way(""), "", Candidate.Origin.Beginning),
            ClearTextMessages(memory) { it.length == 1 },
            Trials(),
        ) { repeatedInVain < 2 }

    private fun hear(
        number: Int,
        vararg says: Int,
    ): Candidates.Outcome<Way, String> {
        val body = memory.allocate(says.size.bytes, ByteOrder.BIG_ENDIAN)
        for (b in says) body.writeByte(b.toByte())
        body.resetForRead()
        return try {
            candidates.offer(
                HandshakeFragment(HandshakeType.Certificate, says.size, number, 0, says.size, body),
                Arrival(record++, now),
                ::react,
            )
        } finally {
            body.freeNativeMemory()
        }
    }

    private fun react(
        at: Candidate<Way, String>,
        message: HandshakeMessage,
    ): Reaction<Way, String> {
        val said = message.body.u8(0)
        tried += "${at.step.text}+$said"
        if (!fits(at.step.text, said)) return Reaction.Refused(DtlsFailureReason.HandshakeFailure, restsOn)
        val way = at.step.text + said
        val conversation = at.conversation.fork().also { it.heard(message) }
        return Reaction.Taken(Candidate(conversation, Way(way), "after $way", Candidate.Origin.Took(message, at)))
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
        assertEquals(DtlsFailureReason.HandshakeFailure, assertIs<Refusal.Because>(candidates.lastRefusal).why)
        hear(0, 1)
        assertEquals(Refusal.None, candidates.lastRefusal)
    }

    /** All of it is needed: the message alone, a new record, a second later, no other content, and our own repetitions in vain. */
    @Test
    fun aRefusedMessageThatThePeerRepeatsEndsTheSearch() {
        fits = { _, _ -> false }
        repeatedInVain = 2
        hear(0, 7)
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7), "too soon")
        now += RetransmitTimer.FIRST
        record = 0
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7), "the network's copy of the same record")
        repeatedInVain = 1
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7), "it may answer a damaged copy of ours")
        repeatedInVain = 2
        assertIs<Candidates.Outcome.Hopeless>(hear(0, 7))
        hear(0, 8)
        assertIs<Candidates.Outcome.NothingNew>(hear(0, 7), "not all it says")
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
    fun theWorkIsLimitedWhateverComes() {
        for (number in 0..7) for (says in 0..99) hear(number, says)
        assertTrue(candidates.all.size <= Candidates.MAX_CANDIDATES, "${candidates.all.size} ways")
        assertTrue(tried.size <= Trials.PER_HANDSHAKE, "${tried.size} trials")
        assertEquals(tried.size, tried.toSet().size, "nothing is tried twice")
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

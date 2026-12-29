@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.ReadBuffer
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The sans-io [StunTransaction] driven over a synthetic clock (no wall time, no I/O). Asserts the
 * RFC 8489 §6.2.1 retransmission schedule as observable state (the arming deadlines and emitted
 * sends), never a wall-clock budget (directive #4).
 */
class StunTransactionTest {
    private val txId = TransactionId(0xDEADBEEFu, 0x0BADF00Du, 0xFEEDFACEu)
    private val t0 = Instant.fromEpochMilliseconds(0)

    private fun newTransaction(): StunTransaction {
        val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, txId).encode()
        return StunTransaction(txId, request)
    }

    @Test
    fun startSendsFirstRequestAndArmsInitialRto() {
        val tx = newTransaction()
        val out = tx.handle(StunTransactionEvent.Start, t0)
        assertEquals(1, out.count { it is StunTransactionOutput.SendRequest })
        assertEquals(t0 + 500.milliseconds, tx.nextDeadline())
    }

    @Test
    fun retransmitsWithDoublingRtoUpToRcThenTimesOut() {
        val tx = newTransaction()
        var now = t0
        val intervals = mutableListOf<Long>()

        var sends = tx.handle(StunTransactionEvent.Start, now).sends()
        var failed = false
        var prev = now
        while (!failed) {
            val deadline = tx.nextDeadline() ?: error("timer disarmed before timeout")
            intervals += (deadline - prev).inWholeMilliseconds
            now = deadline
            prev = deadline
            val out = tx.handle(StunTransactionEvent.TimerExpired, now)
            sends += out.sends()
            failed = out.any { it is StunTransactionOutput.Failed }
        }

        assertEquals(StunRetransmitPolicy.DEFAULT_RC, sends, "exactly Rc requests are sent")
        // Retransmit gaps double: 500, 1000, 2000, 4000, 8000, 16000, then the 16×RTO final wait.
        assertEquals(listOf(500L, 1000, 2000, 4000, 8000, 16000, 8000), intervals)
        assertTrue(tx.isTerminal)
        assertNull(tx.nextDeadline())
    }

    @Test
    fun customPolicyScheduleIsHonored() {
        val policy = StunRetransmitPolicy(rto = 100.milliseconds, maxTransmissions = 3, finalWaitRtoMultiple = 4)
        val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, txId).encode()
        val tx = StunTransaction(txId, request, policy)
        var now = t0
        var prev = t0
        val intervals = mutableListOf<Long>()
        var sends = tx.handle(StunTransactionEvent.Start, now).sends()
        var failed = false
        while (!failed) {
            val deadline = tx.nextDeadline() ?: error("disarmed early")
            intervals += (deadline - prev).inWholeMilliseconds
            now = deadline
            prev = deadline
            val out = tx.handle(StunTransactionEvent.TimerExpired, now)
            sends += out.sends()
            failed = out.any { it is StunTransactionOutput.Failed }
        }
        assertEquals(3, sends)
        assertEquals(listOf(100L, 200, 400), intervals) // 100, 2×100, then Rm×RTO = 4×100 final wait
    }

    @Test
    fun singleTransmissionPolicyGoesStraightToFinalWait() {
        // Rc = 1: after the sole request, the next timer is the final wait, then TimedOut.
        val policy = StunRetransmitPolicy(maxTransmissions = 1)
        val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, txId).encode()
        val tx = StunTransaction(txId, request, policy)
        assertEquals(1, tx.handle(StunTransactionEvent.Start, t0).sends())
        // Straight to the Rm×RTO wait (500 × 16 = 8000 ms), no second request.
        assertEquals(t0 + (StunRetransmitPolicy.DEFAULT_RM * 500).milliseconds, tx.nextDeadline())
        val out = tx.handle(StunTransactionEvent.TimerExpired, tx.nextDeadline()!!)
        assertEquals(0, out.sends())
        assertTrue(out.any { it is StunTransactionOutput.Failed })
    }

    @Test
    fun matchingResponseCompletesAndStopsRetransmission() {
        val tx = newTransaction()
        tx.handle(StunTransactionEvent.Start, t0)

        val response = decodeResponse()
        val out = tx.handle(StunTransactionEvent.ResponseReceived(response), t0 + 120.milliseconds)
        assertEquals(1, out.count { it is StunTransactionOutput.Completed })
        assertTrue(tx.isTerminal)
        assertNull(tx.nextDeadline())
        // A late timer after completion is a no-op.
        assertTrue(tx.handle(StunTransactionEvent.TimerExpired, t0 + 999.milliseconds).isEmpty())
    }

    @Test
    fun responseWithDifferentTransactionIdIsIgnored() {
        val tx = newTransaction()
        tx.handle(StunTransactionEvent.Start, t0)
        val other =
            StunMessageBuilder
                .of(StunClass.SuccessResponse, StunMethod.Binding, TransactionId(1u, 2u, 3u))
                .encode()
        val otherMsg = (StunMessage.decode(other) as StunDecodeResult.Success).message
        assertTrue(tx.handle(StunTransactionEvent.ResponseReceived(otherMsg), t0 + 10.milliseconds).isEmpty())
        assertTrue(!tx.isTerminal)
        assertEquals(t0 + 500.milliseconds, tx.nextDeadline())
    }

    @Test
    fun seededTransactionIdsAreDeterministic() {
        // Directive #2: entropy is injected, so a fixed seed replays the same id.
        assertEquals(TransactionId.random(Random(42)), TransactionId.random(Random(42)))
    }

    private fun decodeResponse(): StunMessage {
        val bytes: ReadBuffer =
            StunMessageBuilder.of(StunClass.SuccessResponse, StunMethod.Binding, txId).encode()
        return (StunMessage.decode(bytes) as StunDecodeResult.Success).message
    }

    private fun List<StunTransactionOutput>.sends(): Int = count { it is StunTransactionOutput.SendRequest }

    /** When each request goes out and when it has failed, in milliseconds. */
    private fun times(policy: StunRetransmitPolicy): List<Long> {
        val start = Instant.fromEpochSeconds(0)
        val id = TransactionId.random(Random(1))
        val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, id).encode()
        val tx = StunTransaction(id, request, policy)
        tx.handle(StunTransactionEvent.Start, start)
        val times = arrayListOf(0L)
        while (true) {
            val at = tx.nextDeadline() ?: return times
            tx.handle(StunTransactionEvent.TimerExpired, at)
            times += (at - start).inWholeMilliseconds
        }
    }

    @Test
    fun theGapsAreCappedAndTheEndStays() {
        val rfc = StunRetransmitPolicy()
        assertEquals(listOf(0L, 500, 1_500, 3_500, 7_500, 15_500, 31_500, 39_500), times(rfc))
        assertEquals(39_500.milliseconds, rfc.timeout)
        val capped = rfc.withGapsUpTo(4.seconds)
        assertEquals(listOf(0L, 500, 1_500, 3_500, 7_500, 11_500, 15_500, 19_500, 23_500, 27_500, 31_500, 35_500, 39_500), times(capped))
        assertEquals(rfc.timeout, capped.timeout)
        // Longer than any interval of its own: it is what it was.
        assertEquals(times(rfc), times(rfc.withGapsUpTo(20.seconds)))
        val short = StunRetransmitPolicy(rto = 100.milliseconds, maxTransmissions = 3, finalWaitRtoMultiple = 4)
        assertEquals(times(short), times(short.withGapsUpTo(4.seconds)))
    }
}

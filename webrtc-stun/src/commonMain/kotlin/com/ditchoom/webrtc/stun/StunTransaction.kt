@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.ReadBuffer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The client-side retransmission policy for a STUN request over an unreliable transport
 * (RFC 8489 §6.2.1). Defaults are the RFC's: an initial [rto] of 500 ms, [maxTransmissions] `Rc` = 7
 * requests total, the RTO doubling after each, and a final wait of `Rm` × RTO ([finalWaitRtoMultiple]
 * = 16) after the last request before the transaction is declared timed out.
 */
@InternalStunApi
public data class StunRetransmitPolicy(
    public val rto: Duration = DEFAULT_RTO,
    public val maxTransmissions: Int = DEFAULT_RC,
    public val finalWaitRtoMultiple: Int = DEFAULT_RM,
) {
    init {
        require(maxTransmissions >= 1) { "Rc must be >= 1" }
        require(finalWaitRtoMultiple >= 1) { "Rm must be >= 1" }
    }

    @InternalStunApi
    public companion object {
        /** RFC 8489 §6.2.1 default initial RTO. */
        public val DEFAULT_RTO: Duration = 500.milliseconds

        /** RFC 8489 §6.2.1 `Rc`: total requests sent before giving up. */
        public const val DEFAULT_RC: Int = 7

        /** RFC 8489 §6.2.1 `Rm`: multiple of RTO to wait after the last request. */
        public const val DEFAULT_RM: Int = 16
    }
}

/** An event fed to a [StunTransaction] (sans-io: the driver owns I/O and the clock). */
@InternalStunApi
public sealed interface StunTransactionEvent {
    /** Kick off the transaction: send the first request and arm the first retransmit timer. */
    @InternalStunApi
    public data object Start : StunTransactionEvent

    /** The retransmit/timeout timer reached [StunTransaction.nextDeadline]. */
    @InternalStunApi
    public data object TimerExpired : StunTransactionEvent

    /** A candidate response arrived (already parsed); ignored unless its transaction id matches. */
    @InternalStunApi
    public data class ResponseReceived(
        public val message: StunMessage,
    ) : StunTransactionEvent
}

/** A side effect the driver must perform, returned from [StunTransaction.handle]. */
@InternalStunApi
public sealed interface StunTransactionOutput {
    /**
     * Transmit these request bytes on the wire. A **fresh read-view** of the request is handed out on
     * every (re)transmission, so a driver whose socket write advances the buffer position cannot
     * exhaust the shared request on retransmit #2+.
     */
    @InternalStunApi
    public data class SendRequest(
        public val datagram: ReadBuffer,
    ) : StunTransactionOutput

    /** The matching success/error response arrived; the transaction is done. */
    @InternalStunApi
    public data class Completed(
        public val response: StunMessage,
    ) : StunTransactionOutput

    /** No response after `Rc` requests + the final wait; the transaction failed. */
    @InternalStunApi
    public data class Failed(
        public val reason: StunTransactionFailure,
    ) : StunTransactionOutput
}

/** Why a [StunTransaction] terminated unsuccessfully — a typed reason, never a string (directive #3). */
@InternalStunApi
public sealed interface StunTransactionFailure {
    /** `Rc` requests were sent and the final `Rm × RTO` wait elapsed with no response. */
    @InternalStunApi
    public data object TimedOut : StunTransactionFailure
}

/**
 * A single sans-io STUN client transaction (RFC 8489 §6.2). It owns **truth, not I/O**: a pure
 * `handle(event, now): List<Output>` plus [nextDeadline] — no dispatcher, no clock, no socket, no
 * coroutine (DESIGN_PRINCIPLES §6). The driver reads the clock, performs [StunTransactionOutput]s,
 * and re-arms its timer from [nextDeadline]; the same machine therefore runs under `runTest` virtual
 * time on every platform.
 *
 * Retransmission follows [policy]: request #1 on [StunTransactionEvent.Start], then a retransmit each
 * time the timer expires with the RTO doubling, up to `Rc` requests, then one final `Rm × RTO` wait
 * before [StunTransactionFailure.TimedOut]. The transaction id in [request] must be [transactionId]
 * (seeded entropy is injected upstream — see [TransactionId.random]); responses whose id differs are
 * ignored, so a driver may fan one datagram out to several live transactions.
 *
 * **Ownership:** the transaction takes [request]. It has to outlive every retransmission — each
 * [StunTransactionOutput.SendRequest] is a fresh *view* of it, not a copy — so it is released when the
 * transaction goes terminal, whether that is a response or a timeout. A caller that reuses the buffer
 * afterwards is reading memory the allocator has taken back.
 */
@InternalStunApi
public class StunTransaction(
    public val transactionId: TransactionId,
    private val request: ReadBuffer,
    private val policy: StunRetransmitPolicy = StunRetransmitPolicy(),
) {
    private var transmissions = 0
    private var armedDeadline: Instant? = null
    private var currentInterval: Duration = policy.rto
    private var awaitingFinalWait = false
    private var terminal = false

    /** The armed retransmit/timeout instant, or null when none is pending (not started, or terminal). */
    public fun nextDeadline(): Instant? = armedDeadline

    /** True once the transaction has completed or failed; further events are no-ops. */
    public val isTerminal: Boolean get() = terminal

    public fun handle(
        event: StunTransactionEvent,
        now: Instant,
    ): List<StunTransactionOutput> {
        if (terminal) return emptyList()
        return when (event) {
            StunTransactionEvent.Start -> onStart(now)
            StunTransactionEvent.TimerExpired -> onTimer(now)
            is StunTransactionEvent.ResponseReceived -> onResponse(event.message)
        }
    }

    private fun onStart(now: Instant): List<StunTransactionOutput> {
        if (transmissions != 0) return emptyList() // idempotent: Start only fires once
        transmissions = 1
        currentInterval = policy.rto
        armAfterSend(now)
        return listOf(StunTransactionOutput.SendRequest(request.slice()))
    }

    private fun onTimer(now: Instant): List<StunTransactionOutput> {
        if (awaitingFinalWait) {
            goTerminal()
            return listOf(StunTransactionOutput.Failed(StunTransactionFailure.TimedOut))
        }
        transmissions++
        currentInterval *= 2 // RTO, 2·RTO, 4·RTO, … (RFC 8489 §6.2.1)
        armAfterSend(now)
        return listOf(StunTransactionOutput.SendRequest(request.slice()))
    }

    // After sending the k-th request, arm either the next (doubled) retransmit or, once the Rc-th
    // request has gone out, the single final Rm × RTO wait before timing out (RFC 8489 §6.2.1).
    private fun armAfterSend(now: Instant) {
        armedDeadline =
            if (transmissions >= policy.maxTransmissions) {
                awaitingFinalWait = true
                now + policy.rto * policy.finalWaitRtoMultiple
            } else {
                now + currentInterval
            }
    }

    private fun onResponse(message: StunMessage): List<StunTransactionOutput> {
        if (message.transactionId != transactionId) return emptyList()
        goTerminal()
        return listOf(StunTransactionOutput.Completed(message))
    }

    /**
     * Abandon this transaction without an answer, releasing the request it still holds.
     *
     * [goTerminal] is reached by a response, a timeout, or a failure — every way a transaction *finishes*.
     * It is not reached when one is simply **dropped**: consent revocation sweeps the checklist, and an
     * ICE restart swaps the whole generation, and neither delivers an event to the transactions they
     * discard. Their `request` buffers were then never released, so a session torn down mid-check leaked
     * one per pair in flight. This is the discharge those paths were missing.
     *
     * Idempotent, and safe after a real terminal transition: `goTerminal` guards on [terminal] and
     * `releaseIfOwnable` is itself idempotent.
     */
    public fun abandon() {
        goTerminal()
    }

    // No more retransmissions will be emitted, so nothing refers to `request` any more — see the class
    // KDoc's ownership note. `handle` short-circuits on `terminal`, so this runs exactly once.
    private fun goTerminal() {
        terminal = true
        armedDeadline = null
        request.releaseIfOwnable()
    }
}

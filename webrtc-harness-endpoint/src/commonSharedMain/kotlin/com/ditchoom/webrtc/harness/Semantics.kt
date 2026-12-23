@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.harness

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.readText
import com.ditchoom.webrtc.DataChannel
import com.ditchoom.webrtc.DataChannelState
import com.ditchoom.webrtc.NativePeerConnection
import com.ditchoom.webrtc.NegotiationNeed
import com.ditchoom.webrtc.PeerConnectionState
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.SelectedPath
import com.ditchoom.webrtc.ice.CandidatePair
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.association.Reliability
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.PeerMessageLimit
import com.ditchoom.webrtc.sdp.DataChannelParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

// ─────────────────────────────────────────────────────────────────────────────────────────────────────
// Data-channel SEMANTICS interop (docs/DC_SEMANTICS_INTEROP_DESIGN.md, Phase-1 close-out item #2).
//
// Every interop lane used to prove exactly one thing: one reliable-ordered DCEP channel round-trips one
// 4-byte message. That proves ESTABLISHMENT (ICE + DTLS + SCTP INIT + one DCEP OPEN) — not the data-channel
// semantics the library actually implements. This file adds the phase sequence that does, run back-to-back
// over ONE long-lived association INSIDE the existing lanes (so every lane gains the whole matrix, and CI
// grows no new jobs):
//
//   s1/large      SCTP fragmentation + reassembly far past one MTU, byte-identity checked, sized against
//                 the peer's advertised `a=max-message-size` (RFC 8841 §6) + a probe AT that ceiling
//   s2/unordered  `ordered=false` — the DCEP channel type is honored end-to-end and still delivers
//   s3/partial    PR-SCTP (RFC 3758): MaxRetransmits(0) + MaxLifetime — the profiles are accepted, and an
//                 abandoned message does not WEDGE the stream (the peer processed our FORWARD-TSN)
//   s4/multiplex  three concurrent channels, mixed profiles — per-stream demux over one association
//   s5/reverse    the ANSWERER originates a channel (our lanes only — foreign peers stay dumb reflectors)
//   s7/close-one  ONE channel closed mid-session (RFC 8831 §6.7 stream reset): its neighbour keeps
//                 echoing, the peer's channel closed, and the recycled stream id opens and works again
//   s9/idle       the session is held open, silent, past a whole RFC 7675 revocation window — so the peer
//                 has to be answering our consent checks, or the pair is declared dead and the phase fails
//   s8/restart    the network moves under the session: the harness switches this peer onto a SECOND
//                 carrier and WE restart ICE (RFC 8445 §9) — the pair moves, the association does not
//   s10/foreign   the same window from the other end: the PEER restarts and we have to DETECT it from its
//                 offer alone (both credentials changed) and answer it — s8 and s10 are exclusive
//   s6/close      the `DONE` handshake, then a graceful association SHUTDOWN (RFC 4960 §9.2)
//
// The ids are stable log labels, not a chronology: `s6` tears the association down, so it is by
// construction LAST and every phase added afterwards sorts before it. `s9` is the newest phase and runs
// before `s8`, which is the one that deliberately breaks the path it is standing on.
//
// THE ONE ASYMMETRY THAT SHAPES ALL OF IT: our side is always the offerer, and the far side may be a
// browser — where we cannot inject behaviour beyond the W3C `RTCDataChannel` API. So the answerer is a
// dumb, scenario-agnostic REFLECTOR (echo every message back on the channel it arrived on) and EVERY
// scenario decision and assertion lives here, in our Kotlin. Channel labels are self-describing for logs,
// getStats and pcaps, but drive NO behaviour on the reflector.
// ─────────────────────────────────────────────────────────────────────────────────────────────────────

/** The control channel's label — kept historical so every existing lane's logs read exactly as before. */
internal const val CTL_LABEL: String = "harness"

/** Both sides agree the run is over. Sent by the offerer on [CTL_LABEL], reflected verbatim. */
internal const val DONE_MARKER: String = "DONE"

/** The cue that tells our answerer to originate the reverse-direction channel (s5). Reflected verbatim. */
internal const val REVERSE_CUE: String = "REVERSE"

/**
 * The second lifecycle word (s10, issue #87): the payload the offerer writes into [Slot.PeerRestart] to ask
 * the ANSWERER for a fresh ICE generation. It rides the rendezvous mailbox rather than the control channel
 * because by the time it is sent the carrier under the data path has already been switched away — a word on
 * a channel whose path has just stopped working would arrive, if at all, only after the thing it asks for.
 */
internal const val PEER_RESTART_CUE: String = "RESTART"

/**
 * The line a peer prints when it has acted on [PEER_RESTART_CUE] and published its restart offer, followed
 * by the round number. Every answerer family prints exactly this token — `run-interop.sh` greps it, the same
 * discipline as s7's `dc close:` and s8's `re-answered round 1`, because a peer's own report is the only
 * place a third-party stack speaks for itself.
 */
internal const val PEER_RESTART_REPORT: String = "peer-initiated restart: re-offered round"

/** The label the ANSWERER opens for s5; the offerer waits for an incoming channel with exactly it. */
internal const val REVERSE_LABEL: String = "s5/reverse"

/**
 * s7's three channels: the one closed mid-session, the neighbour that must survive it, and the channel
 * reopened on the recycled id. Self-describing for logs, `getStats` and pcaps — and `run-interop.sh` greps
 * the first two out of a BROWSER's own log, which is the only place the far side's view is visible.
 */
private const val CLOSE_ONE_VICTIM_LABEL = "s7/victim"
private const val CLOSE_ONE_KEEP_LABEL = "s7/keep"
private const val CLOSE_ONE_REOPEN_LABEL = "s7/reopen"

/**
 * s8's witness channel: opened immediately BEFORE the ICE restart, so the phase proves the association
 * carries a channel *across* a restart and not merely one that predates the whole exchange. Its neighbour
 * in the assertion is the control channel, open since before phase 0.
 */
private const val RESTART_WITNESS_LABEL = "s8/witness"

/** s10's witness channel — the same role [RESTART_WITNESS_LABEL] plays for s8, across the peer's restart. */
private const val FOREIGN_WITNESS_LABEL = "s10/witness"

/**
 * The line `run-interop.sh` watches for before it flips this peer onto the second carrier. The phase then
 * parks on the mailbox until the harness acknowledges the switch, so neither side ever guesses at timing
 * (directive #4). Change it here and in `run-interop.sh`'s `$CARRIER_SWITCH_CUE` together.
 */
internal const val CARRIER_SWITCH_CUE = "s8/restart: awaiting the carrier switch"

/**
 * How many times s7 tries to open a channel onto the closed stream id before calling the peer's half of
 * the reset absent. Each attempt is separated by a full neighbour round trip, so this is a bound on
 * OBSERVED progress (directive #4), not a wall-clock budget: one RTT is normally enough, and three
 * covers an impaired path that lost the peer's RE-CONFIG and had to retransmit it.
 */
private const val RECYCLE_PROBES = 3

/** How many small messages a burst phase sends. */
private const val BURST = 50
private const val PR_BURST = 20

/** The largest payload a peek decodes as text — above it a message is binary and is echoed unread. */
private const val MAX_PEEK_BYTES = 64

/** Per-phase watchdog: bounds ONE phase so a wedged phase cannot eat the whole semantics budget. */
private val PHASE_TIMEOUT = 45.seconds

/**
 * s8's own watchdog. Longer than [PHASE_TIMEOUT] because the phase contains two nested waits no other
 * phase has — the orchestrator's carrier switch, then a full offer/answer round plus ICE reconvergence —
 * and each is separately bounded below. Still a watchdog: on a healthy path the phase finishes in the time
 * one gathering + one checklist takes.
 */
private val RESTART_PHASE_TIMEOUT = 90.seconds

/** How long s8 waits for the session to reconverge on a NEW pair after the re-offer is published. */
private val RESTART_CONVERGE_WAIT = 30.seconds

/** How long s8 waits for `restartIce()` to report that a renegotiation round is owed. */
private val RENEGOTIATION_WAIT = 5.seconds


/** How long a single echo is waited for inside a phase (strictly under [PHASE_TIMEOUT]). */
private val ECHO_WAIT = 25.seconds

/** The `BEGIN`/`DONE` control round-trips — small, reliable-ordered, but crossing a real impaired path. */
private val CTL_TIMEOUT = 15.seconds

/** The window for an ADVISORY probe (an assumed, unadvertised ceiling) — "no echo" there is an expected
 *  answer, not a stall, so it must not cost every such lane a full echo window. */
private val ADVISORY_PROBE_WAIT = 8.seconds

/** How long a PR burst is watched. Short by design: what has not arrived is ABANDONED, not late. */
private val PR_COLLECT_WINDOW = 10.seconds

/** PR-SCTP lifetime for `s3/timed` — short enough that the impaired lane genuinely abandons messages. */
private val PR_LIFETIME = 200.milliseconds

/**
 * The `a=max-message-size` to assume when the peer advertises none. RFC 8841 §6 makes the attribute
 * optional and a receiver that omits it is only guaranteed to accept 64 KiB — so that is the conservative
 * floor. Sizing s1 above it would test our stack against a limit the peer never agreed to.
 *
 * Taken from the library rather than restated here: it is the same number the send gate refuses against,
 * and a harness that clamped to its own copy would keep passing while the two drifted apart.
 */
private const val ASSUMED_REMOTE_MAX_MESSAGE_SIZE = PeerMessageLimit.ASSUMED_DEFAULT_BYTES

/** What s1 aims for when the negotiated ceiling allows it — ~167 SCTP fragments at a 1200-byte payload. */
private const val TARGET_LARGE_BYTES = 200 * 1024

/**
 * One phase's verdict. [detail] is a diagnostic string, never a discriminant — [passed] is the
 * discriminant (standing directive #3).
 */
internal data class PhaseOutcome(
    val id: String,
    val passed: Boolean,
    val detail: String,
    val took: Duration,
)

/**
 * Records phase verdicts and prints the machine-readable summary `run-interop.sh` greps. A failed phase is
 * RECORDED and the sequence CONTINUES (decision D2), so one CI run reports everything that is broken
 * instead of one bug per round-trip.
 */
internal class SemanticsReport {
    private val outcomes = mutableListOf<PhaseOutcome>()

    fun record(outcome: PhaseOutcome) {
        outcomes += outcome
        val verdict = if (outcome.passed) "PASS" else "FAIL"
        println("[harness] phase ${outcome.id}: $verdict (+${outcome.took.inWholeMilliseconds}ms) ${outcome.detail}")
    }

    val failed: List<String> get() = outcomes.filter { !it.passed }.map { it.id }

    /** True iff every phase that RAN passed. An empty sequence (all subset out) is vacuously a pass. */
    val allPassed: Boolean get() = outcomes.all { it.passed }

    /** The one greppable line: `run-interop.sh` parses it to warn (non-gating) or fail (gating). */
    fun printSummary() {
        println(
            "[harness] semantics-summary: total=${outcomes.size} passed=${outcomes.count { it.passed }} " +
                "failed=${failed.size} failed-phases=[${failed.joinToString(",")}]",
        )
    }
}

/**
 * The universal REFLECTOR both roles run over their INCOMING data channels: for every channel, echo every
 * message back on that same channel, verbatim. It is deliberately scenario-agnostic — it never reads a
 * label to decide behaviour — so the identical contract is implementable in Pion, in werift, and (the
 * binding constraint) in a browser page holding nothing but the W3C API.
 *
 * The single exception is the historical liveness ritual: the text `ping` is echoed as `pong`, exactly as
 * every lane has always done, so phase 0 is bit-for-bit the old test and existing logs still read the same.
 *
 * Small payloads are peeked as text and published to [events] so a role can act on the lifecycle words
 * (`DONE`, `REVERSE`); a large binary (s1) is never decoded, only echoed.
 */
internal class Reflector(
    private val scope: CoroutineScope,
) {
    /** One reflected message: the channel [label] it arrived on, its [text] (null when binary), its size. */
    internal data class Event(val label: String, val text: String?, val bytes: Int)

    private val _events = Channel<Event>(Channel.UNLIMITED)

    /** Every message this reflector echoed, in arrival order. */
    val events: Channel<Event> get() = _events

    /** Launch the pump-attacher over every channel the peer opens (the W3C `ondatachannel` equivalent). */
    fun start(pc: NativePeerConnection) {
        scope.launch { pc.incomingDataChannels.receiveAsFlow().collect { attach(it) } }
    }

    /** Attach an echo pump to [channel]; it lives until the channel's inbound flow completes. */
    fun attach(channel: DataChannel) {
        val label = channel.config.label
        println("[harness] reflect: incoming data channel \"$label\" ${channel.stream}")
        scope.launch {
            var count = 0
            var bytes = 0L
            // Guarded: this pump is a child of the peer's one background Job, so an uncaught throw here
            // (a send on an association that just tore down) would cancel every sibling loop — signaling,
            // ICE trickle, the state trace — and the peer would report a cancellation instead of the
            // failure that actually happened.
            try {
                channel.messages().collect { message ->
                    val size = message.wireSize()
                    count++
                    bytes += size
                    val text = message.peekText()
                    val rendered = if (text != null) "data=\"$text\"" else "data=<${size}B binary>"
                    println("[harness] reflect \"$label\": size=$size msg#$count rxBytes=$bytes $rendered")
                    // Verbatim echo — the whole reflector contract, and now verbatim in KIND as well as in
                    // bytes: echoing the payload itself sends a peer's `WebRTC String` back as a string
                    // rather than flattening it to binary, which is what makes a browser lane able to assert
                    // `typeof event.data`. `ping`→`pong` is the one historical exception (phase 0), kept so
                    // the establishment ritual is unchanged on every lane.
                    if (text == "ping") channel.send(textBuffer("pong")) else channel.send(message)
                    _events.trySend(Event(label, text, size))
                }
                println("[harness] reflect \"$label\": inbound closed after $count message(s), $bytes bytes")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                println("[harness] reflect \"$label\": stopped after $count message(s) — ${e::class.simpleName}: ${e.message}")
            }
        }
    }

    /** Await a reflected message whose text is [expected], or null when [timeout] elapses first. */
    suspend fun awaitText(
        expected: String,
        timeout: Duration,
    ): Event? = awaitEvent(timeout) { it.text == expected }

    /** Await a reflected message matching [predicate], or null when [timeout] elapses first. */
    suspend fun awaitEvent(
        timeout: Duration,
        predicate: (Event) -> Boolean,
    ): Event? =
        withTimeoutOrNull(timeout) {
            var event = _events.receive()
            while (!predicate(event)) event = _events.receive()
            event
        }
}

/**
 * The offerer's control channel: phase 0's ping→pong plus the `BEGIN <phase>` / `DONE` lifecycle. Every
 * word is reflected verbatim by the far side, so each is a synchronous round-trip — which makes it both a
 * log-correlation marker (decision D3) and a liveness barrier between phases. The completion handshake
 * replaces the old teardown-timing race (`FLUSH_LINGER` racing `ECHO_TIMEOUT`) with an explicit, greppable
 * agreement that the run is over.
 */
internal class ControlChannel(
    private val channel: DataChannel,
) {
    private val inbox = Channel<String>(Channel.UNLIMITED)

    /** The SCTP stream this channel was opened on. s8 asserts it is the same one after an ICE restart. */
    val stream: DataChannelState get() = channel.stream

    /** Launch the single collector over the control channel's inbound flow. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            // Guarded for the same reason as the reflector pump: a teardown mid-run must not cancel the
            // peer's sibling loops. A stopped collector simply makes the next exchange time out — which is
            // exactly the failure the phase should report.
            try {
                channel.messages().collect { message ->
                    inbox.trySend(message.peekText() ?: "<${message.wireSize()}B binary>")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                println("[harness] ctl: inbound stopped — ${e::class.simpleName}: ${e.message}")
            }
        }
    }

    /** Send [text] and return whatever came back, or null when [timeout] elapsed with no reply. */
    suspend fun roundTrip(
        text: String,
        timeout: Duration = CTL_TIMEOUT,
    ): String? {
        channel.send(textBuffer(text))
        return withTimeoutOrNull(timeout) { inbox.receive() }
    }

    /** Send [text] and require exactly [expect] back; false = the association is not delivering. */
    suspend fun exchange(
        text: String,
        expect: String,
        timeout: Duration = CTL_TIMEOUT,
    ): Boolean {
        val reply = roundTrip(text, timeout)
        if (reply != expect) println("[harness] ctl: sent \"$text\", expected \"$expect\", got ${reply?.let { "\"$it\"" } ?: "<timeout>"}")
        return reply == expect
    }

    /** Phase 0 — the liveness ritual every lane has always run; returns the reply for the historical log. */
    suspend fun pingPongReply(timeout: Duration): String? = roundTrip("ping", timeout)

    /** `BEGIN <id>` — the per-phase marker that makes every peer's log, pcap and getStats self-correlating. */
    suspend fun begin(id: String): Boolean = exchange("BEGIN $id", "BEGIN $id")

    /** `DONE` — both sides agree the run is over; the offerer then starts the graceful SHUTDOWN. */
    suspend fun done(): Boolean = exchange(DONE_MARKER, DONE_MARKER)
}

/** One entry of the offerer's compiled-in phase sequence. [watchdog] bounds this phase alone. */
private class Phase(
    val id: String,
    val watchdog: Duration = PHASE_TIMEOUT,
    val body: suspend () -> Verdict,
)

/**
 * What s8 needs from the offerer's signaling driver, which owns the rendezvous sockets and the
 * offer/answer rounds — kept an interface so the phase asserts, and `Main.kt` signals, exactly as
 * everywhere else in this file. The other phases need none of this: s8 is the only one whose property
 * spans a renegotiation.
 */
internal interface RestartSignaling {
    /**
     * Suspend until the orchestrator reports it has moved this peer onto its second carrier (it publishes
     * one record into the shared mailbox once the route is flipped). False = it never did, so there is no
     * carrier switch to restart across and the phase must say so rather than restart into the same path.
     */
    suspend fun awaitCarrierSwitch(): Boolean

    /** Create the next round's offer — which carries the fresh ICE generation — and publish it. */
    suspend fun reoffer()

    /**
     * Suspend until the peer's answer to the restart round has been applied, and judge it against its
     * answer to the initial round (see [judgeReanswer] for what the two rounds are being asked). Null =
     * no re-answer arrived in time, which on a foreign lane is the plainest failure there is: the peer
     * cannot renegotiate at all.
     *
     * Awaited BEFORE the reconvergence wait, because it is the more specific diagnostic — a peer that
     * never re-answered and a peer that re-answered wrongly both surface as "never reconverged", and only
     * this can tell them apart.
     */
    suspend fun awaitPeerReanswer(): ReanswerVerdict?

    /**
     * Suspend until this peer has GATHERED a candidate at the carrier address this run was configured with
     * ([IceRestartPhase.ExpectCarrier.carrierIp], which the driver watches for as candidates arrive) — i.e.
     * until the STUN binding coturn hands back is the new carrier's public address.
     *
     * This, not the selected pair's local end, is where the carrier shows up on the OFFERER's side. A pair
     * is a local candidate against a remote one, and the local end that wins is routinely a host or relay
     * candidate whose address the route change never touched (in practice the peer's own relay allocation
     * wins against our host socket) — our public identity appears only in the reflexive candidate we
     * gathered. An address that no generation before the switch could have learned is exactly what proves
     * the new generation went out through the new carrier.
     */
    suspend fun awaitCarrierPublicAddress(): Boolean

    /**
     * Publish the [PEER_RESTART_CUE] lifecycle word (s10) — the harness's only way to make a third-party
     * stack restart, since none of them restarts on its own when somebody else's carrier moves.
     */
    suspend fun cuePeerRestart()

    /**
     * Suspend until the peer's OWN restart offer has been applied and answered, and judge both descriptions
     * the round produced (see [ForeignRestartEvidence]). Null = no offer arrived in time, which is the
     * plainest failure there is: the peer cannot originate a renegotiation at all.
     *
     * Awaited BEFORE reconvergence for the same reason [awaitPeerReanswer] is: "never reconverged" is what a
     * peer that never re-offered, a peer that re-offered without restarting, and a side that failed to
     * detect a restart all look like from the pair alone.
     */
    suspend fun awaitPeerRestartRound(): ForeignRestartEvidence?
}

/** A phase result before it is stamped with its elapsed time. */
private class Verdict(
    val passed: Boolean,
    val detail: String,
)

/**
 * Run the semantics sequence over the live association (offerer only) and return the report. The list is
 * compiled in, not signalled: the reflector never needs to know which scenario is running, so there is
 * nothing to tell it. `WEBRTC_SCENARIOS` may SUBSET the list for debugging; by default all of it runs.
 *
 * [remoteMaxMessageSize] is the peer's `a=max-message-size` as the limit it binds us to (RFC 8831 §6.6).
 */
internal suspend fun runSemanticsPhases(
    bg: CoroutineScope,
    pc: NativePeerConnection,
    ctl: ControlChannel,
    reflector: Reflector,
    restart: RestartSignaling,
    cfg: HarnessConfig,
    clock: () -> Instant,
    remoteMaxMessageSize: PeerMessageLimit,
): SemanticsReport {
    val report = SemanticsReport()
    val phases =
        buildList {
            add(Phase("s1") { phaseLarge(pc, remoteMaxMessageSize) })
            add(Phase("s2") { phaseUnordered(pc) })
            add(Phase("s3") { phasePartialReliable(pc, ctl) })
            add(Phase("s4") { phaseMultiplex(bg, pc) })
            if (cfg.reverseChannel) add(Phase("s5") { phaseReverse(ctl, reflector) })
            add(Phase("s7") { phaseCloseOneChannel(pc) })
            // s9 sits here, on a path that every other property has just been proven over and that s8 has
            // not yet broken. It costs its hold in wall clock and nothing else — the peer needs no cue and
            // does nothing but stay silent — so it runs on the foreign lanes too, which is where the
            // interop statement actually lives.
            when (val idle = cfg.consentIdle) {
                ConsentIdlePhase.Off -> Unit
                is ConsentIdlePhase.Hold ->
                    add(Phase("s9", idle.duration + PHASE_TIMEOUT) { phaseConsentIdle(pc, ctl, idle, cfg.consentTimeout, clock) })
            }
            // s8 runs here, LAST of the mid-session phases: s6 (below, in Main.kt) closes the whole
            // association, so nothing can follow it. See the id note in this file's header. It is also the
            // right place for it independently — it is the one phase that BREAKS the path it runs on, so
            // every other property is proven before the network moves.
            // s8 and s10 are the same window from the two ends of it, so a lane runs exactly one of them:
            // both break the path they stand on, and the second would have to prove its reconvergence
            // against a pair the first had just moved. Which one runs is the config's [IceRestartPhase],
            // named case by case so a new direction is a compile error here rather than a silent omission.
            when (val restartPhase = cfg.iceRestart) {
                IceRestartPhase.Off, is IceRestartPhase.PrefersDeadAddress -> Unit // the second is the answerer's: see awaitMoveBack
                IceRestartPhase.AnyNewPath, is IceRestartPhase.ExpectCarrier ->
                    add(Phase("s8", RESTART_PHASE_TIMEOUT) { phaseIceRestart(pc, ctl, restart, restartPhase) })
                is IceRestartPhase.ForeignInitiated ->
                    add(Phase("s10", RESTART_PHASE_TIMEOUT) { phaseForeignRestart(pc, ctl, restart, restartPhase) })
                // s11 (issue #102) is s8's phase body with its trigger removed — same window, same
                // assertions, same second offer/answer round. Only the decision to restart moves, from us
                // to IceRestartPolicy.OnNetworkChange reacting to a real interface disappearing.
                is IceRestartPhase.Automatic ->
                    add(Phase("s11", RESTART_PHASE_TIMEOUT) { phaseIceRestart(pc, ctl, restart, restartPhase) })
            }
        }

    for (phase in phases) {
        if (!cfg.runsScenario(phase.id)) {
            println("[harness] phase ${phase.id}: SKIPPED (not in WEBRTC_SCENARIOS)")
            continue
        }
        val startedAt = clock()
        // The BEGIN marker is itself the phase's first assertion: if the control round-trip does not come
        // back, the association is not delivering and the phase has failed before it began.
        //
        // A phase that THROWS (the association tore down mid-burst → WebRtcException) is a recorded
        // failure like any other, never an escape from the sequence: decision D2 is record-and-continue,
        // and the remaining phases still carry diagnostic value (they will fail the same way, visibly).
        val verdict =
            try {
                if (!ctl.begin(phase.id)) {
                    Verdict(false, "the BEGIN marker never round-tripped — the association is not delivering")
                } else {
                    withTimeoutOrNull(phase.watchdog) { phase.body() }
                        ?: Verdict(false, "phase watchdog fired after ${phase.watchdog}")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // the semantics budget expired around us — structured cancellation, not a verdict
            } catch (e: Exception) {
                Verdict(false, "threw ${e::class.simpleName}: ${e.message}")
            }
        report.record(PhaseOutcome(phase.id, verdict.passed, verdict.detail, clock() - startedAt))
    }
    return report
}

// ── s1: fragmentation / reassembly of a message far past one MTU ─────────────────────────────────────

/**
 * The flagship proof: ONE message of ~200 KB (or the negotiated ceiling, whichever is smaller) must come
 * back byte-identical. At a 1200-byte SCTP payload that is ~167 DATA chunks carrying B/E bits — so a green
 * s1 means our fragmentation, the peer's reassembly, both receive windows and the congestion controller
 * all interoperated, in BOTH directions. It is the single highest-value true-semantics proof.
 *
 * The interop hazard is `a=max-message-size` (RFC 8841 §6): a peer only guarantees to RECEIVE what it
 * advertised, so the payload is clamped to `min(ours, theirs)` — and a second probe is sent AT exactly that
 * ceiling (decision D5), which is the only thing that proves we actually read and honour the peer's
 * advertisement rather than getting away with a number that happens to sit under every default.
 *
 * The two are separate verdicts on purpose. Pion advertises nothing (so the ceiling is our assumed 64 KiB)
 * and does not echo a message at exactly 65536 — with the payload clamped straight TO the ceiling that read
 * as "fragmentation is broken against Pion", which was false: at 48 KiB it reassembles perfectly.
 */
private suspend fun phaseLarge(
    pc: NativePeerConnection,
    remoteMaxMessageSize: PeerMessageLimit,
): Verdict {
    val ceiling = negotiatedMaxMessageSize(remoteMaxMessageSize)
    // The fragmentation proof deliberately sits BELOW the ceiling (three quarters of it), so that "can this
    // stack fragment and reassemble" and "does it accept a message at exactly the limit" are two separate
    // verdicts. Collapsing them hid the first behind the second on the Pion lane, where the ceiling is only
    // 64 KiB: one blunt failure instead of "fragmentation works, the exact-limit message does not".
    val largeSize = minOf(TARGET_LARGE_BYTES, ceiling / 4 * 3)
    val channel = pc.createDataChannel(DataChannelConfig(label = "s1/large"))

    val large = echoIsIdentical(channel, largeSize, seed = 0x5EED)
    if (!large.passed) return large

    // A peer that advertised its ceiling promised to receive it, so wait the full echo window for it; an
    // ASSUMED ceiling gets a short window, because "no echo" there is an expected outcome, not a stall.
    // `Unlimited` is a promise too — the peer said it would take anything, so the clamp below leaves the
    // probe at OUR ceiling and failing there is its defect, not our assumption's.
    val advertised =
        when (remoteMaxMessageSize) {
            PeerMessageLimit.NotYetNegotiated, PeerMessageLimit.AssumedDefault -> false
            PeerMessageLimit.Unlimited, is PeerMessageLimit.Advertised -> true
        }
    val boundary = echoIsIdentical(channel, ceiling, seed = 0x0B0E, wait = if (advertised) ECHO_WAIT else ADVISORY_PROBE_WAIT)
    if (boundary.passed) {
        return Verdict(true, "${largeSize}B echoed byte-identical, and so did a boundary probe at exactly the ${ceiling}B ceiling")
    }
    // A peer that ADVERTISED `a=max-message-size` promised to receive that much, so failing at exactly its
    // own number is a real interop defect and fails the phase. A peer that advertised NOTHING never made
    // that promise — the ceiling is our RFC 8841 §6 assumption — so the probe is reported as an observation
    // and the fragmentation proof stands on its own. (Pion v3 advertises none and does not take 65536.)
    return Verdict(
        passed = !advertised,
        detail =
            if (advertised) {
                "${largeSize}B echoed byte-identical, but the peer did NOT echo a message at the ${ceiling}B it advertised: ${boundary.detail}"
            } else {
                "${largeSize}B echoed byte-identical (fragmentation + reassembly proven); the peer advertised no " +
                    "max-message-size and did not echo one at the assumed ${ceiling}B ceiling — advisory, not a promise it broke"
            },
    )
}

/**
 * min(what we advertise, what the peer advertised) — the largest message the peer agreed to receive.
 *
 * The `when` is what keeps `a=max-message-size:0` from clamping the phase to zero bytes: RFC 8841 §6's
 * `0` means *no* limit, so `Unlimited` leaves our own ceiling standing rather than becoming the minimum.
 * As a `Long?` that case arrived as a literal 0 and read as the tightest ceiling there is.
 */
private fun negotiatedMaxMessageSize(remote: PeerMessageLimit): Int {
    val ours = DataChannelParameters.DEFAULT_MAX_MESSAGE_SIZE
    val theirs =
        when (remote) {
            // Nothing was read from the answer at all — the same conservative floor as silence, since a
            // ceiling we never saw is not one we may assume away.
            PeerMessageLimit.NotYetNegotiated, PeerMessageLimit.AssumedDefault -> ASSUMED_REMOTE_MAX_MESSAGE_SIZE
            PeerMessageLimit.Unlimited -> ours
            is PeerMessageLimit.Advertised -> remote.bytes
        }
    println("[harness] max-message-size: ours=$ours theirs=$theirs (from $remote) → ceiling=${minOf(ours, theirs)}")
    return minOf(ours, theirs).toInt()
}

/** Send a [size]-byte deterministic pattern and require the echo to be byte-identical. */
private suspend fun echoIsIdentical(
    channel: DataChannel,
    size: Int,
    seed: Int,
    wait: Duration = ECHO_WAIT,
): Verdict {
    channel.send(patternBuffer(size, seed))
    val message =
        withTimeoutOrNull(wait) { channel.messages().firstOrNull() }
            ?: return Verdict(false, "no echo of the ${size}B message within $wait")
    // A pattern goes out as `WebRTC Binary`; a peer that echoed `WebRTC String` did not echo it verbatim,
    // and decoding its characters into bytes here would compare equal and hide the PPID it changed.
    val echo =
        message.binaryOrNull()
            ?: return Verdict(false, "the ${size}B binary message was echoed as a TEXT message — the peer did not echo it in kind")
    if (echo.remaining() != size) {
        return Verdict(false, "echo is ${echo.remaining()}B but ${size}B was sent — reassembly truncated or split the message")
    }
    val mismatch = echo.firstPatternMismatch(size, seed)
    return if (mismatch < 0) {
        Verdict(true, "${size}B echoed byte-identical")
    } else {
        Verdict(false, "echo differs from the sent pattern at byte $mismatch of $size — fragment reorder or corruption")
    }
}

// ── s2: unordered delivery ───────────────────────────────────────────────────────────────────────────

/**
 * `ordered=false` (DCEP channel type DATA_CHANNEL_RELIABLE_UNORDERED). A burst of index-tagged messages
 * must all come back — asserted as SET equality, never sequence: an unordered channel is *permitted* to
 * reorder, so asserting arrival order would be asserting the opposite of what we negotiated.
 *
 * Honest limit: a clean path rarely reorders, so here this proves the channel type is honored end-to-end
 * and still delivers reliably — not that reordering is TOLERATED. That is why the same phase also runs on
 * the impaired lane (decision D6), where netem's delay jitter produces real reordering, and why the
 * deterministic vnet suites remain the hard reordering gate.
 */
private suspend fun phaseUnordered(pc: NativePeerConnection): Verdict {
    val channel = pc.createDataChannel(DataChannelConfig(label = "s2/unordered", delivery = DeliveryOrder.Unordered))
    for (i in 0 until BURST) channel.send(textBuffer("s2#$i"))
    val seen = collectTagged(channel, "s2#", BURST, ECHO_WAIT)
    val missing = (0 until BURST).filterNot { it in seen }
    val reordered = seen.toList() != seen.sorted()
    return if (missing.isEmpty()) {
        val order = if (reordered) "arrival was REORDERED (the real proof — tolerated end-to-end)" else "arrival happened to be in order (clean path)"
        Verdict(true, "all $BURST unordered messages echoed; $order")
    } else {
        Verdict(false, "${missing.size}/$BURST unordered messages never echoed (first missing indices: ${missing.take(10)})")
    }
}

// ── s3: partial reliability (PR-SCTP) ────────────────────────────────────────────────────────────────

/**
 * Two PR profiles on two channels — `MaxRetransmits(0)` (RFC 3758 limited retransmission) and
 * `MaxLifetime` (timed reliability). Both are ORDERED, which is what makes the assertion sharp: if the far
 * side did not process our FORWARD-TSN after we abandoned a message, its cumulative TSN would never
 * advance and every later message on that stream would stall behind the hole. So "later messages still
 * arrive" and "the reliable control channel still round-trips" are the real interop proofs.
 *
 * Deliberately NOT asserted: that all N arrive. These channels are ALLOWED to lose messages — on the
 * impaired lane they must — so a count assertion would contradict the profile we negotiated.
 */
private suspend fun phasePartialReliable(
    pc: NativePeerConnection,
    ctl: ControlChannel,
): Verdict {
    val rexmit = pc.createDataChannel(DataChannelConfig(label = "s3/rexmit", reliability = Reliability.MaxRetransmits(0)))
    val timed = pc.createDataChannel(DataChannelConfig(label = "s3/timed", reliability = Reliability.MaxLifetime(PR_LIFETIME)))

    for (i in 0 until PR_BURST) rexmit.send(textBuffer("s3r#$i"))
    for (i in 0 until PR_BURST) timed.send(textBuffer("s3t#$i"))

    val gotRexmit = collectTagged(rexmit, "s3r#", PR_BURST, PR_COLLECT_WINDOW)
    val gotTimed = collectTagged(timed, "s3t#", PR_BURST, PR_COLLECT_WINDOW)

    // The no-wedge assertion: the reliable-ordered control channel must still round-trip after the
    // abandonments. Had the peer not processed our FORWARD-TSN, this is where we would be stuck.
    val alive = ctl.exchange("ALIVE s3", "ALIVE s3")

    val rexmitDetail = describePartial("s3/rexmit", gotRexmit)
    val timedDetail = describePartial("s3/timed", gotTimed)
    return when {
        !alive ->
            Verdict(false, "$rexmitDetail; $timedDetail; but the association WEDGED — the control channel stopped round-tripping after the PR bursts")
        gotRexmit.isEmpty() && gotTimed.isEmpty() ->
            Verdict(false, "the peer echoed NOTHING on either PR channel — the PR profiles were not usable end-to-end")
        else ->
            Verdict(true, "$rexmitDetail; $timedDetail; the association kept delivering afterwards (no wedge)")
    }
}

/**
 * Describe what came back on a PR channel. A GAP (a delivered index higher than the delivered count) is
 * the observable signature of a receiver that advanced past an abandoned TSN — i.e. it processed our
 * FORWARD-TSN. Reported as evidence, never gated on: on a clean path nothing is abandoned, so there is
 * legitimately no gap to observe.
 */
private fun describePartial(
    label: String,
    seen: Set<Int>,
): String {
    val gapped = seen.isNotEmpty() && seen.max() + 1 > seen.size
    val note = if (gapped) " WITH A GAP (the peer advanced past an abandoned TSN — FORWARD-TSN processed)" else " (nothing abandoned on this path)"
    return "$label delivered ${seen.size}/$PR_BURST$note"
}

// ── s4: multiple concurrent channels over one association ────────────────────────────────────────────

/**
 * Three channels opened back-to-back with mixed profiles, each carrying its own tagged message. The proof
 * is DEMUX: every echo must return on the channel it was sent on (RFC 8832 §6 stream-id assignment, RFC
 * 4960 per-stream delivery) — so a stack that collapsed streams or crossed ids fails here even though each
 * individual message round-trips fine.
 */
private suspend fun phaseMultiplex(
    bg: CoroutineScope,
    pc: NativePeerConnection,
): Verdict {
    val channels =
        listOf(
            pc.createDataChannel(DataChannelConfig(label = "s4/a")) to "s4a",
            pc.createDataChannel(DataChannelConfig(label = "s4/b", delivery = DeliveryOrder.Unordered)) to "s4b",
            pc.createDataChannel(DataChannelConfig(label = "s4/c", reliability = Reliability.MaxRetransmits(3))) to "s4c",
        )

    // Collectors first, then the sends: an unordered channel can deliver its echo before a later send
    // returns, and a collector attached afterwards would miss it.
    val collectors =
        channels.map { (channel, tag) ->
            bg.async {
                val echoed =
                    try {
                        withTimeoutOrNull(ECHO_WAIT) { channel.messages().firstOrNull()?.peekText() }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        println("[harness] s4: collector for $tag stopped — ${e::class.simpleName}: ${e.message}")
                        null
                    }
                tag to echoed
            }
        }
    for ((channel, tag) in channels) channel.send(textBuffer(tag))

    val echoes = collectors.awaitAll().toMap()
    val wrong = echoes.filter { (tag, echoed) -> echoed != tag }.keys
    return if (wrong.isEmpty()) {
        Verdict(true, "3 concurrent channels (ordered / unordered / partial-reliable) each echoed on their OWN stream")
    } else {
        Verdict(false, "per-channel demux failed for ${wrong.sorted()} — echoes: $echoes")
    }
}

// ── s5: reverse direction (our lanes only) ───────────────────────────────────────────────────────────

/**
 * The one phase a foreign peer cannot play: the ANSWERER originates a channel and WE reflect it,
 * exercising our DCEP responder path (odd stream-id parity, RFC 8832 §6) over a real association rather
 * than only in the vnet. Enabled only when both endpoints are ours (`WEBRTC_REVERSE`, set by
 * `run-interop.sh` for the native⇄native / jvm⇄native lanes) so every foreign reflector stays dumb.
 *
 * The offerer's part: cue the phase on the control channel, then observe an INCOMING channel labelled
 * [REVERSE_LABEL] deliver a message that our own reflector echoed. The answerer asserts the echo itself.
 */
private suspend fun phaseReverse(
    ctl: ControlChannel,
    reflector: Reflector,
): Verdict {
    if (!ctl.exchange(REVERSE_CUE, REVERSE_CUE)) {
        return Verdict(false, "the reverse-phase cue never round-tripped on the control channel")
    }
    val event =
        reflector.awaitEvent(PHASE_TIMEOUT) { it.label == REVERSE_LABEL }
            ?: return Verdict(false, "the answerer never opened an incoming \"$REVERSE_LABEL\" channel within $PHASE_TIMEOUT")
    return Verdict(true, "reflected ${event.bytes}B on the answerer-originated \"$REVERSE_LABEL\" channel (our DCEP responder path)")
}

// ── s7: per-channel close (RFC 8831 §6.7 close = RFC 6525 stream reset) ──────────────────────────────

/**
 * Close ONE data channel mid-session and keep using its neighbour. Until the RE-CONFIG work landed, the
 * only close this stack could perform was the association-wide SHUTDOWN of s6 — so what a green s6 proved
 * was that ONE session ends cleanly, never that ONE channel of many can. This phase proves the latter,
 * against a foreign stack, asserting three separate properties in order:
 *
 *  1. **the neighbour survives.** `s7/keep` still round-trips after `s7/victim` is closed. This is the
 *     failure mode that makes per-channel close worth proving on the wire at all: a reset that took the
 *     association (or the wrong stream) with it would still look like a "successful close" locally.
 *  2. **the PEER's channel closed.** Observable to us as the victim's stream id becoming REUSABLE. RFC
 *     8831 §6.7 closes a channel by resetting BOTH directions, and our stack hands an id to a new open
 *     only once both RFC 6525 exchanges have completed — the second being the peer's own outgoing reset,
 *     which it sends *because its data channel closed*. So a new channel landing on the victim's id is
 *     the offerer-side proof of the far side's close: exactly the kind of thing a dumb reflector can
 *     never report to us, and the reason every assertion lives here (decision D4).
 *  3. **a recycled id still works.** The reopened channel echoes. A peer that kept the old stream's SSN
 *     state would read the new channel's first ordered message (SSN 0) as a duplicate and drop it, so an
 *     echo is what proves the reset actually cleared the far side's per-stream state — the property that
 *     keeps a long-lived session from walking off the end of the 16-bit stream space.
 *
 * The deterministic siblings are `DataChannelCloseTest` (the SCTP stack pair, virtual time) and
 * `PeerConnectionRoundTripTest.closing_one_channel_keeps_its_neighbour_and_recycles_the_stream_id` (the
 * whole stack over the vnet). This phase is that same sequence run against an independent implementation.
 */
private suspend fun phaseCloseOneChannel(pc: NativePeerConnection): Verdict {
    val victim = pc.createDataChannel(DataChannelConfig(label = CLOSE_ONE_VICTIM_LABEL)).opened()
    val keep = pc.createDataChannel(DataChannelConfig(label = CLOSE_ONE_KEEP_LABEL)).opened()
    val victimId = victim.stream

    // Baseline BEFORE the close: both channels must already round-trip. Without it, a silent neighbour
    // below would be reported as "the close broke it" when the truth could be "it never worked".
    if (!echoesBack(victim, "s7v#0")) {
        return Verdict(false, "\"$CLOSE_ONE_VICTIM_LABEL\" (stream $victimId) never echoed BEFORE the close — there was nothing live to close")
    }
    if (!echoesBack(keep, "s7k#0")) {
        return Verdict(false, "\"$CLOSE_ONE_KEEP_LABEL\" (stream ${keep.stream}) never echoed BEFORE the close — there was no live neighbour to preserve")
    }

    println("[harness] s7/close-one: closing \"$CLOSE_ONE_VICTIM_LABEL\" (stream $victimId), keeping \"$CLOSE_ONE_KEEP_LABEL\" (stream ${keep.stream})")
    victim.close()

    // (1) The neighbour survives. This round trip is also a full RTT of real, observed progress on the
    // association — which is what gives the peer's half of the reset time to arrive before the first
    // probe below, without a sleep anywhere (directive #4).
    if (!echoesBack(keep, "s7k#1")) {
        return Verdict(
            false,
            "closing \"$CLOSE_ONE_VICTIM_LABEL\" (stream $victimId) took its neighbour with it — " +
                "\"$CLOSE_ONE_KEEP_LABEL\" (stream ${keep.stream}) stopped echoing within $ECHO_WAIT",
        )
    }

    // (2) The peer reset its half — i.e. its channel closed — which is what frees the id for reuse.
    var probes = 0
    var reopened: DataChannel? = null
    while (reopened == null && probes < RECYCLE_PROBES) {
        probes++
        val candidate = pc.createDataChannel(DataChannelConfig(label = CLOSE_ONE_REOPEN_LABEL)).opened()
        println("[harness] s7/close-one: reopen probe $probes/$RECYCLE_PROBES landed on stream ${candidate.stream} (want the closed $victimId)")
        if (candidate.stream == victimId) {
            reopened = candidate
        } else if (probes < RECYCLE_PROBES && !echoesBack(keep, "s7k#${probes + 1}")) {
            // A probe that misses is not itself a failure — the peer's RE-CONFIG may still be in flight —
            // but an association that stopped delivering while we wait is, and it is a different defect.
            return Verdict(false, "the association stopped delivering while waiting for stream $victimId to be handed back (after $probes probe(s))")
        }
    }
    if (reopened == null) {
        return Verdict(
            false,
            "stream $victimId was never handed back across $RECYCLE_PROBES opens: the peer never reset its own half of " +
                "\"$CLOSE_ONE_VICTIM_LABEL\", so its data channel did not close (RFC 8831 §6.7 resets BOTH directions)",
        )
    }

    // (3) …and the id is genuinely usable again, on the wire, not just in our bookkeeping.
    return if (echoesBack(reopened, "s7r#0")) {
        Verdict(
            true,
            "closed \"$CLOSE_ONE_VICTIM_LABEL\" mid-session: its neighbour kept echoing, the peer reset its own half " +
                "(stream $victimId came back after $probes probe(s)), and a new channel on the recycled id echoed",
        )
    } else {
        Verdict(
            false,
            "stream $victimId was recycled and reopened as \"$CLOSE_ONE_REOPEN_LABEL\", but the peer never echoed on it within " +
                "$ECHO_WAIT — its per-stream state outlived the reset",
        )
    }
}

// ── s9: RFC 7675 consent freshness over a real peer (issue #80) ───────────────────────────────────────

/**
 * Hold the session open, sending nothing, for longer than a whole RFC 7675 revocation window — then prove
 * it still works.
 *
 * **The hole this fills.** Every other phase finishes in well under one consent interval; measured across a
 * full local matrix, only two lanes kept a session alive long enough to put even a single consent check on
 * the wire, and none came close to a revocation window. So nothing in CI had ever established that a
 * long-lived session stays up, or that Chrome / Firefox / WebKit / Pion / werift answer the RFC 7675 §4.1
 * Binding requests we pace at them. That is precisely the gap a consent-pacing defect (issue #73) shipped
 * through: checks that could outlast the window they exist to defend, invisible because no session lived
 * that long.
 *
 * **Why it is a real assertion and not a sleep.** During the hold the association is silent — the dcSCTP
 * subset has no HEARTBEAT on purpose (ARCHITECTURE §11.2), because ICE consent freshness owns path liveness — so the
 * only thing keeping the pair alive is the consent exchange itself. If the peer does not answer, our agent
 * revokes at [consentTimeout] and the session goes [PeerConnectionState.Lost], which this phase sees and
 * reports. It also proves the NAT mapping survives on nothing but consent traffic, which is the same
 * property from the middlebox's side.
 *
 * **What it does not prove, stated rather than implied.** It cannot tell "the peer answered our checks"
 * apart from "we sent none and therefore never revoked" — a silent path and a silent agent look identical
 * from here. That half is the deterministic gate's: `IceConsentTerminalTest` pins the §4.1 pacing under
 * virtual time, and `PeerConnectionRestartTest` pins that a session whose peer stops answering really does
 * reach a terminal failure. This phase is the other half — that a *real* foreign stack answers what those
 * fixtures prove we send.
 *
 * The lane must therefore have compressed the window below the hold, or the phase is watching nothing at
 * all; that is a failure here rather than a silent pass, because an env var that did not reach the peer is
 * exactly how this phase would rot into a 10-second sleep that always says PASS.
 */
private suspend fun phaseConsentIdle(
    pc: NativePeerConnection,
    ctl: ControlChannel,
    idle: ConsentIdlePhase.Hold,
    consentTimeout: Duration,
    clock: () -> Instant,
): Verdict {
    if (idle.duration <= consentTimeout) {
        return Verdict(
            false,
            "the hold (${idle.duration}) does not outlast the consent window (${consentTimeout}), so nothing could " +
                "have been revoked and nothing is proven — set WEBRTC_IDLE_MS above WEBRTC_CONSENT_TIMEOUT_MS",
        )
    }
    val before =
        livePair(pc.connectionState.value)
            ?: return Verdict(false, "the session is not riding a known pair (${pc.connectionState.value}) — there is nothing to keep alive")
    val ctlStream = ctl.stream
    println("[harness] s9/idle: holding ${idle.duration} of silence over ${describe(before)} (consent window $consentTimeout)")

    // Watch for the session leaving Connected. Returning null here IS the measurement: the full hold really
    // elapsed on the real clock with the session live throughout.
    val startedAt = clock()
    val lost = withTimeoutOrNull(idle.duration) { pc.connectionState.first { it !is PeerConnectionState.Connected } }
    val held = clock() - startedAt
    if (lost != null) {
        return Verdict(
            false,
            "the session dropped to $lost after $held of silence — the peer stopped answering our RFC 7675 §4.1 " +
                "consent checks (or stopped sending its own, which revokes it on its side and then on ours)",
        )
    }

    // Still Connected is necessary but not sufficient: the pair has to still CARRY something. A control
    // round trip is the smallest proof, and it also re-establishes that the NAT mapping the consent traffic
    // has been holding open is the one the data path is still using.
    if (ctl.stream != ctlStream) {
        return Verdict(false, "the control channel moved from stream $ctlStream to ${ctl.stream} across the idle — the association was rebuilt")
    }
    if (!ctl.exchange("ALIVE s9", "ALIVE s9")) {
        return Verdict(false, "the session says Connected after $held of silence, but the control channel no longer round-trips")
    }
    val after = livePair(pc.connectionState.value)
    val pairNote = if (after == before) "on the same pair" else "having re-nominated onto ${after?.let(::describe) ?: "no known pair"}"
    return Verdict(
        true,
        "held $held of silence — longer than the $consentTimeout revocation window — and the session stayed up $pairNote: " +
            "the peer answers our RFC 7675 consent checks, and the path (and its NAT mapping) survived on nothing else",
    )
}

// ── s8: ICE restart across a mid-session carrier switch (RFC 8445 §9) ─────────────────────────────────

/**
 * The network moves under a live session and the session survives it. `run-interop.sh` runs this lane on a
 * `carrier-switch` topology — the offerer is dual-homed behind TWO NAT gateways — and flips its default
 * route onto the second one mid-run, so the public identity every remote candidate is aimed at stops
 * working. We then restart ICE, carry a SECOND offer/answer round over the same rendezvous mailbox, and
 * assert the three properties that make a restart worth having over a reconnect:
 *
 *  1. **the association is untouched.** The control channel — the same object, on the same stream id, open
 *     since before phase 0 — still round-trips afterwards, and so does [RESTART_WITNESS_LABEL], opened
 *     immediately before the switch. RFC 8445 §9 promises exactly this ("data can continue to be sent
 *     using existing data sessions"); a stack that quietly rebuilt DTLS/SCTP underneath would surface here
 *     as a dead channel or a renumbered stream, and nowhere else.
 *  2. **the pair moved to the NEW carrier.** Not merely "some different pair": the reconverged pair's local
 *     address must be the second carrier's public address ([IceRestartPhase.ExpectCarrier]). That is the
 *     only thing separating a genuine re-route from a reconvergence onto the carrier we just left — which,
 *     since the old sockets stay bound through a restart, is a real possible outcome and not a hypothetical.
 *  3. **nothing closed.** Both channels are still on the stream ids they had before the restart. s7 has
 *     just established that a closed channel is observable here precisely as a recycled id, so an id that
 *     did not move is a positive statement that neither channel was closed and reopened underneath us.
 *     It also says the association survived on the PEER's side: a peer that tore its own down could not
 *     echo, whatever our stream ids read.
 *  4. **the peer restarted, rather than merely reconverging.** Read off its own re-answer — both ICE
 *     credentials replaced, the DTLS fingerprint unchanged — see [judgeReanswer]. Properties 1–3 are all
 *     satisfiable by a peer doing the wrong thing on a forgiving path, which is why the lanes that run
 *     this against Pion, werift and the browsers (issue #71) assert this one too.
 *
 * The deterministic sibling is `PeerConnectionRestartTest` (whole stack, vnet, virtual time). This phase is
 * that property over real kernels, real NATs and a real route change.
 */
private suspend fun phaseIceRestart(
    pc: NativePeerConnection,
    ctl: ControlChannel,
    signaling: RestartSignaling,
    expectation: IceRestartPhase,
): Verdict {
    val before =
        livePair(pc.connectionState.value)
            ?: return Verdict(false, "the session is not riding a known pair (${pc.connectionState.value}) — there is nothing to restart from")
    val ctlStream = ctl.stream

    val witness = pc.createDataChannel(DataChannelConfig(label = RESTART_WITNESS_LABEL)).opened()
    val witnessStream = witness.stream
    if (!echoesBack(witness, "s8w#0")) {
        return Verdict(false, "\"$RESTART_WITNESS_LABEL\" (stream $witnessStream) never echoed BEFORE the restart — nothing live to carry across it")
    }

    // Park until the orchestrator has actually moved us onto the second carrier. Restarting before the
    // route flips would reconverge on the carrier we are still on and prove nothing at all, so this is the
    // phase's real precondition — an observed event, not an interval either side guesses at (directive #4).
    println("[harness] $CARRIER_SWITCH_CUE (currently riding ${describe(before)})")
    if (!signaling.awaitCarrierSwitch()) {
        return Verdict(false, "the harness never reported a carrier switch — the peer was never moved, so a restart would reconverge on the same path")
    }

    // WHO decides to restart is the one thing s8 and s11 do not share, and it is the entire property s11
    // exists to prove. s8 calls restartIce() itself; s11 (issue #102) calls NOTHING — the harness has just
    // taken this peer's local address away, and IceRestartPolicy.OnNetworkChange, watching the production
    // systemNetworkMonitor(), is what has to notice. If the automatic path is broken, s11 sits here until
    // the timeout and says so; s8 could never detect that, because it does the deciding itself.
    val trigger =
        when (expectation) {
            is IceRestartPhase.Automatic -> "the network change alone (nothing called restartIce())"
            else -> {
                pc.restartIce()
                "restartIce()"
            }
        }
    // The signal is half the API: a session cannot renegotiate on its own (it does not own the signaling
    // channel), so a restart that recorded its intent but never asked for a round would strand the session
    // on a path that has just stopped working — silently, which is the failure worth pinning.
    if (withTimeoutOrNull(RENEGOTIATION_WAIT) { pc.negotiationNeeded.first { it is NegotiationNeed.Needed } } == null) {
        return Verdict(false, "$trigger never signaled that a renegotiation round is owed within $RENEGOTIATION_WAIT")
    }
    signaling.reoffer()

    // (0) the PEER restarted — the half of the proof only its answer carries, and the reason these lanes
    // exist against foreign stacks at all (issue #71). Judged before reconvergence because "never
    // reconverged" is what a peer that cannot re-answer, one that re-answered without restarting, and one
    // that rebuilt its transport all look like from the pair alone.
    val reanswer =
        signaling.awaitPeerReanswer()
            ?: return Verdict(false, "the peer never answered our ICE-restart offer — it did not renegotiate at all")
    when (reanswer) {
        is ReanswerVerdict.Restarted -> Unit
        is ReanswerVerdict.TransportRebuilt,
        is ReanswerVerdict.NotRestarted,
        is ReanswerVerdict.Unreadable,
        -> return Verdict(false, reanswer.detail())
    }

    val reconverged =
        withTimeoutOrNull(RESTART_CONVERGE_WAIT) {
            pc.connectionState.first { it is PeerConnectionState.Connected && livePair(it) != before }
        } ?: return Verdict(
            false,
            "the session never reconverged on a new pair within $RESTART_CONVERGE_WAIT — it is ${pc.connectionState.value}, " +
                "still on ${describe(before)} after the carrier under it went away",
        )
    val after =
        livePair(reconverged)
            ?: return Verdict(false, "reconverged to $reconverged, which carries no pair to compare")

    // (1) + (3): the association rode it out. Ids first — a renumbered stream is a rebuilt association, and
    // saying so is more useful than the timeout the round trip would otherwise become.
    if (ctl.stream != ctlStream) {
        return Verdict(false, "the control channel moved from stream $ctlStream to ${ctl.stream} across the restart — the association was rebuilt, not restarted")
    }
    if (witness.stream != witnessStream) {
        return Verdict(false, "\"$RESTART_WITNESS_LABEL\" moved from stream $witnessStream to ${witness.stream} across the restart — the association was rebuilt, not restarted")
    }
    if (!ctl.exchange("ALIVE s8", "ALIVE s8")) {
        return Verdict(false, "the control channel (stream $ctlStream) stopped round-tripping across the restart — the association did not survive it")
    }
    if (!echoesBack(witness, "s8w#1")) {
        return Verdict(false, "\"$RESTART_WITNESS_LABEL\" (stream $witnessStream) stopped echoing across the restart, though the control channel did not")
    }

    // (2) the pair moved — and, where the lane named the carrier it moved us to, our public address moved
    // there with it (see RestartSignaling.awaitCarrierPublicAddress for why the pair alone cannot say so).
    val moved = "ICE restarted onto ${describe(after)} (was ${describe(before)})"
    val survived =
        "both channels kept their streams ($ctlStream, $witnessStream) and still round-trip — so the " +
            "association survived on BOTH sides, since a peer that had torn its own down could not echo; " +
            reanswer.detail()
    return when (expectation) {
        // Unreachable: the phase is only in the sequence when the config asked for it. Named rather than
        // `else`-d so adding a case is a compile error here instead of a silent pass.
        // Unreachable: the phase list gives a foreign-initiated lane s10, never this phase. Named rather
        // than `else`-d for the same reason [Off] is.
        IceRestartPhase.Off, is IceRestartPhase.ForeignInitiated, is IceRestartPhase.PrefersDeadAddress ->
            Verdict(false, "s8 ran with the restart phase disabled — the phase list and the config disagree")
        IceRestartPhase.AnyNewPath ->
            Verdict(true, "$moved; $survived")
        is IceRestartPhase.Automatic ->
            if (signaling.awaitCarrierPublicAddress()) {
                Verdict(
                    true,
                    "the interface carrying the session went away and NOTHING called restartIce(): " +
                        "$moved, reachable at the new carrier ${expectation.carrierIp}; $survived",
                )
            } else {
                Verdict(
                    false,
                    "$moved, but never published a candidate at the new carrier ${expectation.carrierIp} — " +
                        "the automatic restart re-gathered somewhere the far side cannot reach",
                )
            }
        is IceRestartPhase.ExpectCarrier ->
            if (signaling.awaitCarrierPublicAddress()) {
                Verdict(true, "$moved, reachable at the new carrier ${expectation.carrierIp}; $survived")
            } else {
                Verdict(
                    false,
                    "$moved, but the new generation never learned a candidate at the carrier ${expectation.carrierIp} " +
                        "the harness switched us onto — the re-gather did not follow the route change",
                )
            }
    }
}

// ── s10: an ICE restart the FOREIGN peer originates, which we have to detect and answer (issue #87) ──

/**
 * The same window as s8, from the other end of it: the network moves under a live session and the **peer**
 * is the one that restarts ICE. s8 proves foreign stacks *answer* a restart we initiate; this proves the
 * unproven direction — that our JSEP detects a restart somebody else's stack originates and completes it.
 *
 * Our detection rule (see `NativePeerConnection.peerRestarted`) is "an offer whose ufrag **and** pwd both
 * changed", and until this phase it had only ever been tripped by SDP we generated ourselves. What a
 * production stack's re-offer does differently — attribute ordering, `a=setup` on a re-offer, a bundled
 * group restated, `a=tls-id` — is precisely the risk, and none of it is visible to a fixture whose peer is
 * another copy of us.
 *
 * It runs on the same `carrier-switch` topology as s8 and the carrier is still peer A's — ours. So the
 * network really does move under the session, the reconvergence really is a re-route rather than a change
 * of port, and the only thing that differs from s8 is who asks for the new generation. Since no third-party
 * stack restarts because *somebody else's* carrier moved, the ask is explicit: [RestartSignaling.cuePeerRestart]
 * writes the [PEER_RESTART_CUE] lifecycle word into the mailbox the reflector is already polling.
 *
 * Four properties, the middle two being the ones this phase exists for:
 *
 *  1. **the association is untouched** — the control channel and [FOREIGN_WITNESS_LABEL], opened just before
 *     the switch, still round-trip afterwards on the same stream ids (RFC 8445 §9's continuity claim).
 *  2. **the peer really restarted** — read off its own offer against its round-0 answer: both ICE
 *     credentials replaced, DTLS fingerprint kept (RFC 8445 §9 + RFC 8842 §5.5). Without it the lane would
 *     pass against a peer that merely re-offered what it already had, proving nothing about detection.
 *  3. **WE detected it** — read off the answer our JSEP produced: both of OUR credentials replaced and our
 *     fingerprint kept. A stack that had not recognised the offer as a restart answers on the credentials it
 *     already had, and every check it then sends is discarded by an agent that no longer knows that password.
 *     This is the direct statement, and it is observable in nothing else we publish.
 *  4. **traffic moved to the new generation** — the session reconverges on a different pair, and the
 *     re-gather reaches the new carrier's public address, which no earlier generation could have learned.
 *
 * The deterministic sibling is
 * `PeerConnectionRestartTest.we_answer_the_peers_restart_offer_without_re_deciding_our_dtls_role` — which is
 * where the library gap this phase found is pinned (see the PR): answering a peer's `actpass` re-offer used
 * to re-run the initial-offer rule and claim the DTLS role the association had already given away.
 */
private suspend fun phaseForeignRestart(
    pc: NativePeerConnection,
    ctl: ControlChannel,
    signaling: RestartSignaling,
    expectation: IceRestartPhase.ForeignInitiated,
): Verdict {
    val before =
        livePair(pc.connectionState.value)
            ?: return Verdict(false, "the session is not riding a known pair (${pc.connectionState.value}) — there is nothing to restart from")
    val ctlStream = ctl.stream

    val witness = pc.createDataChannel(DataChannelConfig(label = FOREIGN_WITNESS_LABEL)).opened()
    val witnessStream = witness.stream
    if (!echoesBack(witness, "s10w#0")) {
        return Verdict(false, "\"$FOREIGN_WITNESS_LABEL\" (stream $witnessStream) never echoed BEFORE the restart — nothing live to carry across it")
    }

    // Same cue line s8 prints, so the orchestrator's carrier-switch watcher is one mechanism serving both
    // directions rather than two that can drift apart.
    println("[harness] $CARRIER_SWITCH_CUE (currently riding ${describe(before)})")
    if (!signaling.awaitCarrierSwitch()) {
        return Verdict(false, "the harness never reported a carrier switch — the peer was never moved, so a restart would reconverge on the same path")
    }

    signaling.cuePeerRestart()

    val evidence =
        signaling.awaitPeerRestartRound()
            ?: return Verdict(
                false,
                "the peer never re-offered after the restart cue — it did not originate a renegotiation at all, " +
                    "so there was nothing for us to detect",
            )
    // (2) then (3): the peer's own description first, because a peer that never restarted makes our side's
    // behaviour unjudgeable rather than wrong — there was no restart to miss.
    when (val peer = evidence.peerReoffer) {
        is ReanswerVerdict.Restarted -> Unit
        is ReanswerVerdict.TransportRebuilt,
        is ReanswerVerdict.NotRestarted,
        is ReanswerVerdict.Unreadable,
        -> return Verdict(false, peer.detail(RestartWitness.PeerReoffer))
    }
    when (val ours = evidence.ourAnswer) {
        is ReanswerVerdict.Restarted -> Unit
        is ReanswerVerdict.TransportRebuilt,
        is ReanswerVerdict.NotRestarted,
        is ReanswerVerdict.Unreadable,
        -> return Verdict(false, ours.detail(RestartWitness.OurAnswer))
    }

    val reconverged =
        withTimeoutOrNull(RESTART_CONVERGE_WAIT) {
            pc.connectionState.first { it is PeerConnectionState.Connected && livePair(it) != before }
        } ?: return Verdict(
            false,
            "we answered the peer's restart offer with a fresh generation, but the session never reconverged on a new " +
                "pair within $RESTART_CONVERGE_WAIT — it is ${pc.connectionState.value}, still on ${describe(before)}",
        )
    val after =
        livePair(reconverged)
            ?: return Verdict(false, "reconverged to $reconverged, which carries no pair to compare")

    // (1): ids first — a renumbered stream is a rebuilt association, and saying so is more useful than the
    // timeout the round trip would otherwise become.
    if (ctl.stream != ctlStream) {
        return Verdict(false, "the control channel moved from stream $ctlStream to ${ctl.stream} across the peer's restart — the association was rebuilt, not restarted")
    }
    if (witness.stream != witnessStream) {
        return Verdict(false, "\"$FOREIGN_WITNESS_LABEL\" moved from stream $witnessStream to ${witness.stream} across the peer's restart — the association was rebuilt, not restarted")
    }
    if (!ctl.exchange("ALIVE s10", "ALIVE s10")) {
        return Verdict(false, "the control channel (stream $ctlStream) stopped round-tripping across the peer's restart — the association did not survive it")
    }
    if (!echoesBack(witness, "s10w#1")) {
        return Verdict(false, "\"$FOREIGN_WITNESS_LABEL\" (stream $witnessStream) stopped echoing across the peer's restart, though the control channel did not")
    }

    // (4): the pair moved, and our re-gathered generation is reachable at the carrier the harness put us on.
    if (!signaling.awaitCarrierPublicAddress()) {
        return Verdict(
            false,
            "the session reconverged onto ${describe(after)}, but the generation we opened in answer to the peer's " +
                "restart never learned a candidate at the carrier ${expectation.carrierIp} the harness switched us " +
                "onto — our re-gather did not follow the route change",
        )
    }
    return Verdict(
        true,
        "the peer restarted ICE and we detected it: ${evidence.peerReoffer.detail(RestartWitness.PeerReoffer)}; " +
            "${evidence.ourAnswer.detail(RestartWitness.OurAnswer)}; the session reconverged onto ${describe(after)} " +
            "(was ${describe(before)}), reachable at the new carrier ${expectation.carrierIp}, and both channels kept " +
            "their streams ($ctlStream, $witnessStream) and still round-trip — so the association survived on BOTH " +
            "sides, since a peer that had torn its own down could not echo",
    )
}

/**
 * The pair a session state is riding, or null when the state carries none — either it is not a live state,
 * or the backend does not surface its pair ([SelectedPath.Opaque], the browser delegate). One meaning:
 * "there is no pair to name here".
 */
private fun livePair(state: PeerConnectionState): CandidatePair? =
    when (state) {
        is PeerConnectionState.Connected -> knownPair(state.path)
        is PeerConnectionState.Restarting -> knownPair(state.path)
        PeerConnectionState.New, PeerConnectionState.Connecting, is PeerConnectionState.Closed -> null
        is PeerConnectionState.Lost, is PeerConnectionState.Failed -> null
    }

private fun knownPair(path: SelectedPath): CandidatePair? =
    when (path) {
        is SelectedPath.Known -> path.pair
        SelectedPath.Opaque -> null
    }

/** The messages as a flow of copies, which the phases read one at a time. It ends when the channel does, however that came about. */
internal fun DataChannel.messages(): Flow<DataChannelPayload> =
    flow {
        val end =
            receiveEach {
                emit(
                    when (it) {
                        is ReceivedMessage.Text -> DataChannelPayload.Text(it.text)
                        is ReceivedMessage.Binary -> DataChannelPayload.Binary(it.copy())
                    },
                )
            }
        println("[harness] channel \"${config.label}\" ended: $end")
    }

internal suspend fun DataChannel.send(message: DataChannelPayload) =
    when (message) {
        is DataChannelPayload.Text -> send(message.text)
        is DataChannelPayload.Binary -> send(message.bytes)
    }

/** Where a channel stands: `Open` with its SCTP stream id, once it has one. */
internal val DataChannel.stream: DataChannelState get() = state.value

/** This channel, when it has its stream id or will not get one; or as it is after [ECHO_WAIT]. */
private suspend fun DataChannel.opened(): DataChannel {
    withTimeoutOrNull(ECHO_WAIT) { state.first { it != DataChannelState.Connecting } }
    return this
}

/** A pair as one short log token — `srflx 172.30.0.31:40000 → srflx 172.30.0.32:40000`. */
private fun describe(pair: CandidatePair): String =
    "${pair.local.type.token} ${pair.local.address.ip}:${pair.local.address.port} → " +
        "${pair.remote.type.token} ${pair.remote.address.ip}:${pair.remote.address.port}"

/** Send [text] on [channel] and require exactly [text] back — the smallest proof a channel is live. */
private suspend fun echoesBack(
    channel: DataChannel,
    text: String,
    wait: Duration = ECHO_WAIT,
): Boolean {
    channel.send(textBuffer(text))
    return withTimeoutOrNull(wait) { channel.messages().firstOrNull() }?.peekText() == text
}

// ── shared helpers ───────────────────────────────────────────────────────────────────────────────────

/**
 * Collect echoes tagged `<prefix><index>` off [channel] until [want] distinct indices have arrived or
 * [timeout] elapses, returning the index SET that arrived (in arrival order). Always bounded — a
 * partial-reliable burst legitimately never reaches [want].
 */
private suspend fun collectTagged(
    channel: DataChannel,
    prefix: String,
    want: Int,
    timeout: Duration,
): Set<Int> {
    val seen = LinkedHashSet<Int>()
    withTimeoutOrNull(timeout) {
        // `first { … }` collects until the predicate holds, then stops — leaving any later message queued
        // on the channel rather than draining it (the flow is a Channel, not a broadcast).
        channel.messages().first { message ->
            message.peekText()?.removePrefix(prefix)?.toIntOrNull()?.let { seen += it }
            seen.size >= want
        }
    }
    return seen
}

/**
 * Decode a SMALL payload as text without consuming it — the reflector must echo the exact bytes it
 * received, and a phase collector must read a tag without disturbing the buffer. Returns null for an empty
 * payload or one larger than [MAX_PEEK_BYTES] (i.e. every s1 binary), which is never decoded.
 */
internal fun ReadBuffer.peekText(): String? {
    val start = position()
    val n = remaining()
    if (n == 0 || n > MAX_PEEK_BYTES) return null
    val text = readText(n)
    position(start)
    return text
}

/**
 * The tag a phase reads off an echo. A `WebRTC String` message is already characters, so there is nothing
 * to decode and no size bound to apply; a `WebRTC Binary` one goes through the bounded peek above.
 *
 * Every message this harness originates today is binary — [textBuffer] and [patternBuffer] both go out
 * through the `ReadBuffer` send overload — so a [DataChannelPayload.Text] arrival can only come from a peer
 * that sent one. Reading it here is what lets the reflector echo it back in kind.
 */
internal fun DataChannelPayload.peekText(): String? =
    when (this) {
        is DataChannelPayload.Text -> text.toString()
        is DataChannelPayload.Binary -> bytes.peekText()
    }

/**
 * The message's size on the wire — the library's own answer, not a second implementation of it.
 *
 * `DataChannelPayload.wireByteCount` is the number the send gate refuses against (RFC 8841 §6), so a
 * harness that reported its own count could disagree with the stack about what it just sent and keep
 * passing. [textBuffer] sizes a raw `String` and has no payload to ask, so it goes to buffer's
 * `utf8Size()` — which is the same count, guaranteed against the same encoder, rather than a local one.
 */
internal fun DataChannelPayload.wireSize(): Int = wireByteCount.toInt()

/**
 * The buffer behind a **binary** message, or null when a text message arrived instead.
 *
 * Callers report that null rather than coercing it away: the phases that reach for bytes sent a
 * [patternBuffer], so a text arrival means the wrong PPID crossed the wire (RFC 8831 §6.6) — and rendering
 * its characters as bytes would compare equal and hide precisely that.
 */
internal fun DataChannelPayload.binaryOrNull(): ReadBuffer? = (this as? DataChannelPayload.Binary)?.bytes

/**
 * A [size]-byte deterministic pattern, array-free (standing directive #1: no `ByteArray` in a `*Main/`
 * source set). The bytes come from a seeded LCG, so the value at every offset depends on that offset: a
 * reassembly that reorders, duplicates or truncates a fragment produces a mismatch at a KNOWN byte instead
 * of a silently-plausible payload. [firstPatternMismatch] regenerates the same stream to verify, so the
 * payload is never materialised twice.
 */
internal fun patternBuffer(
    size: Int,
    seed: Int,
): ReadBuffer {
    val buffer = BufferFactory.Default.allocate(size.bytes, ByteOrder.BIG_ENDIAN)
    var state = seed
    repeat(size) {
        state = state * LCG_MULTIPLIER + LCG_INCREMENT
        buffer.writeByte(((state ushr 16) and 0xFF).toByte())
    }
    buffer.resetForRead()
    buffer.setLimit(size)
    return buffer
}

/** The first byte offset at which [this] differs from the [size]/[seed] pattern, or -1 when identical. */
internal fun ReadBuffer.firstPatternMismatch(
    size: Int,
    seed: Int,
): Int {
    var state = seed
    for (i in 0 until size) {
        state = state * LCG_MULTIPLIER + LCG_INCREMENT
        if (readByte() != ((state ushr 16) and 0xFF).toByte()) return i
    }
    return -1
}

// The classic ANSI-C LCG constants — arbitrary but fixed, so the pattern is identical on every target.
private const val LCG_MULTIPLIER = 1103515245
private const val LCG_INCREMENT = 12345

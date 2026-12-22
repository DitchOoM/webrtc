@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.DecodedText
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.sctp.DeliveryOrder
import com.ditchoom.webrtc.sctp.EntropyRandom
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.DeliveryReceipt
import com.ditchoom.webrtc.sctp.association.OutgoingStreamCapacity
import com.ditchoom.webrtc.sctp.association.PathIdentity
import com.ditchoom.webrtc.sctp.association.SctpAssociation
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpEvent
import com.ditchoom.webrtc.sctp.association.SctpFailureReason
import com.ditchoom.webrtc.sctp.association.SctpOutput
import com.ditchoom.webrtc.sctp.association.SctpPacketLimit
import com.ditchoom.webrtc.sctp.association.SctpPathProfile
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import com.ditchoom.webrtc.sctp.association.SctpReliability
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import com.ditchoom.webrtc.sctp.association.SendOrigin
import com.ditchoom.webrtc.sctp.association.StreamAddOutcome
import com.ditchoom.webrtc.sctp.association.StreamCount
import com.ditchoom.webrtc.sctp.association.StreamGrowthPolicy
import com.ditchoom.webrtc.sctp.association.StreamResetOutcome
import com.ditchoom.webrtc.sctp.association.StreamResetScope
import com.ditchoom.webrtc.sctp.dcep.ChannelType
import com.ditchoom.webrtc.sctp.dcep.DataChannelDecodeResult
import com.ditchoom.webrtc.sctp.dcep.DataChannelMessage
import com.ditchoom.webrtc.sctp.dcep.Reliability
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * A WebRTC **data-channel multiplexer** (RFC 8831 + DCEP RFC 8832) as a socket [DatagramMachine]: every datagram is one SCTP packet
 * from [peer] to [local], and what the association transmits leaves as datagrams to [peer]. It rides any datagram path, normally
 * a DTLS machine's decrypted side. [openBidirectional] gives a [Connection] whose `send` is one data-channel message and whose
 * `receive` is the inbound message flow.
 *
 * It owns a sans-io [SctpAssociation], and acts only inside the host's turns: a received datagram, a flush, a link lost. The
 * clock is the host's, so there is no timer and no coroutine inside. Consumer `open`/`send`/`close` calls post commands to a queue
 * that the next flush applies, and then call [wake] so the owner of the host runs a turn; suspended callers are resumed from
 * inside a turn by completing their deferred.
 *
 * Stream ids follow RFC 8832 §6: a [SctpRole.Client] opener uses even ids and a [SctpRole.Server] uses odd ids. Closing one channel
 * is an **SCTP stream reset** (RFC 6525 RE-CONFIG, RFC 8831 §6.7): [Connection.close] resets the outgoing stream, the peer answers
 * by resetting its own outgoing half, and only once both directions are reset is the stream id recycled for a future open.
 *
 * The path (RFC 8261 section 6.1) is read from the outlet each flush: when its epoch changes the association is told its path
 * moved, and the largest packet is its size limit.
 */
public class DataChannelMachine internal constructor(
    private val local: PeerKey,
    private val peer: PeerKey,
    private val path: () -> SctpPathShape,
    private val role: SctpRole,
    config: SctpConfig,
    random: Random,
    errorDetection: TransportErrorDetection,
    private val whyEnded: () -> Throwable?,
    private val wake: () -> Unit,
) : DatagramMachine,
    StreamMux<DataChannelPayload> {
    /**
     * @param path what the route in use now is made of; read on the loop, at the first flush and whenever the outlet's epoch moved.
     * @param whyEnded what the layer below knows of the end of these channels: the cause of the exceptions that tell of it.
     * @param wake called, on any thread, when a command waits for the next flush.
     */
    public constructor(
        local: PeerKey,
        peer: PeerKey,
        path: () -> SctpPathShape,
        role: SctpRole,
        config: SctpConfig = SctpConfig(),
        errorDetection: TransportErrorDetection = TransportErrorDetection.CrcOnly,
        whyEnded: () -> Throwable? = { null },
        wake: () -> Unit = {},
    ) : this(local, peer, path, role, config, EntropyRandom(), errorDetection, whyEnded, wake)

    private fun over(reason: SctpFailureReason?) = SctpClosedException(reason, whyEnded())

    private fun sendFailed(
        fate: MessageFate,
        reason: SctpFailureReason?,
    ) = SendFailedException(fate, reason, whyEnded())

    // The association is sans-io and owns no transport, so what the transport guarantees has to be handed
    // to it (ARCHITECTURE §5.1). This is the only place both are in scope, which is why the wiring lives
    // here rather than in SctpConfig: a transport's integrity guarantee is a fact about the transport, not
    // a knob a caller sets beside its RTO bounds.
    private val association = SctpAssociation(config, random, errorDetection = errorDetection)
    private val bufferFactory = config.bufferFactory

    private val inbox = Channel<Command>(Channel.UNLIMITED)

    /**
     * Outgoing work in strict emission order. Carries **releases as well as sends** (see [OutboundItem]):
     * a packet the association has finished with must not be freed while a send of it is still queued
     * ahead, and this queue — which already exists to keep the wire deterministic — is exactly the
     * ordering that makes that impossible.
     */
    private val outbound = ArrayDeque<OutboundItem>()
    private var now: Instant = Instant.fromEpochSeconds(0)
    private var started = false
    private var linkGone = false
    private var seenEpoch: PathEpoch? = null
    private var pathCount = 0u
    private val accepted = Channel<DataChannelConnection>(Channel.UNLIMITED)
    private val channels = HashMap<StreamId, DataChannelConnection>()
    private val pendingOpens = ArrayDeque<OpenCommand>()

    // Inbound user messages that arrived before their channel's DCEP OPEN registered the stream — held
    // briefly (bounded) and flushed when the OPEN lands, so an unordered first message that SCTP delivers
    // ahead of the still-in-order OPEN is not silently lost. Bounded to defeat a peer that never OPENs.
    private val pendingInbound = HashMap<StreamId, ArrayDeque<InboundDelivery>>()

    private sealed interface Life {
        data object Running : Life

        class Over(
            val reason: SctpFailureReason?,
        ) : Life
    }

    private var life: Life = Life.Running

    /** Read by callers on any thread too; what they find when it is late is a closed inbox. */
    private val closed: Boolean get() = life is Life.Over

    /** Why the stack is over; a plain end of the transport or of the association has no reason. */
    private val endReason: SctpFailureReason?
        get() =
            when (val l = life) {
                Life.Running -> null
                is Life.Over -> l.reason
            }

    // The peer's `a=max-message-size` (RFC 8841 §6). Read and written ONLY on the drive loop — the send
    // gate consults it there, and [setPeerMessageLimit] posts rather than assigns — so it needs no
    // synchronization and cannot be observed half-updated by a caller's coroutine.
    private var peerMessageLimit: PeerMessageLimit = PeerMessageLimit.NotYetNegotiated

    /**
     * Which stream ids exist, which are ours to hand out, which are mid-close and which may be reused —
     * one ledger (RFC 8832 §6, RFC 8831 §6.7). It replaces a reuse queue, a half-close map, a parity
     * predicate and a bare `Int` cursor that between them kept the same fact in four places, and it is
     * where an open that cannot be given an id becomes a typed refusal rather than a throw on this loop.
     */
    private val streamIds = StreamIdAllocator(role)

    // How many outgoing streams the association negotiated (RFC 4960 §5.1.1) — the ceiling every stream id
    // this side hands out must sit under. Tracked from SctpOutput.OutgoingCapacityChanged rather than read
    // off the association, because the driver only ever touches the core through the serialized loop and
    // an open parked for want of capacity has to be released by an *event*, not by polling.
    private var outgoingCapacity: OutgoingStreamCapacity = OutgoingStreamCapacity.NotNegotiated

    // Opens that ran out of negotiated stream ids while `streamGrowth` is `AddStreams`: their RFC 6525 §4.5
    // request is on the wire and they are retried when it is answered. The FIRST open to park is what
    // issues the request and the rest ride it — which is also what stops the retry loop from asking again
    // for capacity it is already waiting on.
    private val opensAwaitingCapacity = ArrayDeque<OpenCommand>()

    // Set when an OutgoingCapacityChanged lands inside apply(), drained AFTER the output loop for the same
    // reason reciprocalResets is: dispatching a parked open re-enters the association, and doing that
    // mid-output-list would interleave its packets with the ones already being applied.
    private var capacityGrew = false

    private val streamGrowth = config.streamGrowth

    // Scratch for the reciprocal resets one drive-loop item produced (RFC 8831 §6.7's "when the peer sees
    // that an incoming stream was reset, it also resets its corresponding outgoing stream"). Collected
    // during apply() and issued after it, so the association is never re-entered mid-output-list.
    private val reciprocalResets = LinkedHashSet<StreamId>()

    // Streams we OPENed on which nothing has yet come back. RFC 8832 §6: "before the DATA_CHANNEL_ACK
    // message or any other message has been received on a data channel, all other messages containing
    // user data and belonging to this data channel MUST be sent ordered, no matter whether the data
    // channel is ordered or not." Until the channel is confirmed, user data is therefore forced ordered
    // (see dispatchCommand) — otherwise SCTP may deliver the first payload AHEAD of the still-ordered
    // DCEP OPEN, and a peer that reads the first message on a new stream as necessarily DCEP sees a
    // WebRTC-Binary PPID instead. (Pion does exactly that, and its accept loop dies on the error, so
    // EVERY later channel on that association is lost too — how this was found; see the interop soak.)
    // Only the OPENING side is constrained: on a peer-opened channel we have by definition already
    // received a message on it (the OPEN itself).
    private val unconfirmedOutbound = HashSet<StreamId>()

    // Senders parked by backpressure: their message is already queued in the association, but the send
    // buffer was above the high-water mark when it went in, so their deferred stays incomplete until the
    // buffer drains to the low-water mark. FIFO — the first sender to park is the first released.
    //
    // This is what makes `send()` a backpressure signal on its own: a caller that can outrun the
    // association simply stops being resumed, and the ordinary producer loop needs nothing else.
    // `BufferedDataChannel` sits beside it rather than replacing it, for the producers a suspension cannot
    // serve — one that must decide whether to produce at all this tick, and a multiplexer choosing which
    // channel to feed. Both ask; this one blocks.
    private val awaitingDrain = ArrayDeque<SendCommand>()
    private val highWaterBytes = config.sendBufferHighWaterBytes
    private val lowWaterBytes = config.sendBufferLowWaterBytes

    private val _state = MutableStateFlow<SctpAssociationState>(SctpAssociationState.Closed)

    /** The association lifecycle, surfaced for the PeerConnection layer / tests to await. */
    public val state: StateFlow<SctpAssociationState> get() = _state

    /** True once the stack has torn down (transport close / abort) — test-visible, not public API. */
    internal val isTornDown: Boolean get() = closed

    /**
     * Inbound messages dropped without delivery because they could not be parsed into a typed payload —
     * today only a `WebRTC String` whose bytes are not valid UTF-8 (RFC 8831 §6.6). Test-visible; the
     * session layer surfaces this as a diagnostic.
     */
    internal var discardedInbound: Int = 0
        private set

    // Peer DCEP OPENs this stack would not register, counted by reason. Bounded — there are three reasons
    // — and test-visible only: nothing above this layer surfaces them yet, and a decline is not an error
    // (a duplicate OPEN is the ordinary retransmit case).
    private val declinedOpens = HashMap<InboundOpenDecline, Int>()

    /** How many peer DCEP OPENs were declined for [reason] — test-visible, see [admitInboundOpen]. */
    internal fun declinedInboundOpens(reason: InboundOpenDecline): Int = declinedOpens[reason] ?: 0

    /**
     * The outgoing stream capacity the association settled (RFC 4960 §5.1.1) — test-visible only. It is
     * the ceiling on every stream id this side allocates, and nothing a consumer can otherwise observe.
     */
    internal val negotiatedOutgoingCapacity: OutgoingStreamCapacity get() = outgoingCapacity

    /** Queued-but-unsent user bytes, and how many senders are parked on backpressure — test-visible only. */
    internal val bufferedBytes: Int get() = association.bufferedBytes
    internal val parkedSenders: Int get() = awaitingDrain.size

    /**
     * Receive-window bytes this stack has been handed and not yet credited back (RFC 4960 §3.3.2) —
     * test-visible only, and the one direct read of whether the credit seam is closed.
     *
     * A stack that credited on *delivery* rather than on consumption reads zero here throughout and offers
     * the peer no backpressure whatever, while passing every liveness fixture in this module. This is what
     * tells the two apart.
     */
    internal val outstandingReceiveBytes: Long get() = association.outstandingReceiveBytes

    /**
     * Every [SctpOutput.PathMtuChanged] this stack has seen, in order — test-visible only, and the only
     * place the RFC 8899 search is observable from above the association. Bounded: a search converges in a
     * handful of probes and a raise timer re-opens it at most once every raise interval, so an unbounded
     * list here would still be a slow leak on a session that lives for days.
     */
    internal val pathMtuChanges: List<SctpOutput.PathMtuChanged> get() = pathMtuHistory.toList()
    private val pathMtuHistory = ArrayDeque<SctpOutput.PathMtuChanged>()

    /**
     * Stream ids whose channel closed in both directions and that a future open will reuse — test-visible
     * only. It is the one direct read of "the close finished on the wire": a channel id lands here exactly
     * when its second RFC 6525 reset completes, which no consumer-facing signal reports (the flow closing
     * only means the *local* half is done).
     */
    internal val recycledStreamIds: List<StreamId> get() = streamIds.recycled

    /** The stream-id ledger, so a fixture can assert its invariants (plan residue R5) — test-visible only. */
    internal val streamIdLedger: StreamIdAllocator get() = streamIds

    // ── StreamMux<DataChannelPayload> ──

    override suspend fun openBidirectional(): Connection<DataChannelPayload> = open(DataChannelConfig())

    /**
     * Open a data channel with explicit [config] (label / ordering / reliability) — RFC 8832 §5.1.
     *
     * Returns the narrower [BufferedDataChannel] rather than a bare [Connection] so `bufferedAmount` is
     * reachable without a cast. The [StreamMux] overrides above cannot narrow past the interface they
     * implement, but every channel this stack hands out — opened or accepted — is one of these.
     */
    public suspend fun open(config: DataChannelConfig): BufferedDataChannel {
        val deferred = CompletableDeferred<DataChannelConnection>()
        post(OpenCommand(config, deferred))
        return deferred.await()
    }

    // Hand a command to the drive loop, failing fast with the typed close exception if the stack has torn
    // down (either the `closed` flag is already set, or the inbox was closed under us mid-send) — so a
    // caller never suspends forever on a command that will not be processed.
    private fun post(command: Command) {
        if (!offer(command)) throw over(endReason)
    }

    /** Whether the drive loop will see [command]. The reason of the end is written before the inbox is closed, so after a false it is there. */
    private fun offer(command: Command): Boolean {
        if (closed || inbox.trySend(command).isFailure) return false
        wake()
        return true
    }

    override suspend fun acceptBidirectional(): Connection<DataChannelPayload> = accepted.receive()

    // WebRTC data channels are always bidirectional; a unidirectional view is a bidirectional channel
    // used in one direction (RFC 8831 has no half-open channel type).
    override suspend fun openUnidirectional(): Sender<DataChannelPayload> = open(DataChannelConfig())

    override suspend fun acceptUnidirectional(): Receiver<DataChannelPayload> = accepted.receive()

    /**
     * Tell this stack what the peer's `a=max-message-size` (RFC 8841 §6) said, so a `send` that would
     * overrun it is refused here rather than discovered by the peer (RFC 8831 §6.6 makes exceeding it a
     * MUST NOT). Until told, the stack assumes [PeerMessageLimit.NotYetNegotiated] and applies §6.6's
     * 64 KiB — the only ceiling defensible in the absence of a statement.
     *
     * Non-suspending and posted rather than assigned: the limit is read on the drive loop beside the
     * send it gates, so it is delivered as an ordered item like every other command. Best-effort on a
     * torn-down stack, where nothing will be sent anyway.
     *
     * A session layer that reads SDP (`NativePeerConnection` does) calls this for its consumer. A caller
     * driving this module directly — it is published on its own — is the reason it is public: a peer's
     * ceiling can be known by means other than SDP, and the alternative to saying so is being capped at
     * 64 KiB with no way to raise it.
     */
    public fun setPeerMessageLimit(limit: PeerMessageLimit) {
        if (closed) return
        inbox.trySend(PeerMessageLimitCommand(limit))
        wake()
    }

    override fun onDatagram(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
        now: Nanos,
    ) {
        if (closed || from != peer || on != local) return
        this.now = now.toInstant()
        apply(association.handle(SctpEvent.DatagramReceived(payload), this.now))
        afterEvent()
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) = Unit // a too-large refusal names a limit the next flush reads from the outlet; the association's own timers decide the rest

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) {
        if (on != local) return
        this.now = now.toInstant()
        linkGone = true
        tearDown(null)
        while (outbound.isNotEmpty()) outbound.removeFirst().packet.freeIfNeeded()
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        if (closed) {
            sendQueued(out)
            while (outbound.isNotEmpty()) outbound.removeFirst().packet.freeIfNeeded() // no room now, and no later flush to wait for
            return DatagramWake.Idle
        }
        this.now = now.toInstant()
        val epoch = out.pathEpoch(local)
        if (seenEpoch != epoch) {
            seenEpoch = epoch
            val shape = path()
            apply(
                association.handle(
                    SctpEvent.PathChanged(SctpPathProfile.Assessed(PathIdentity(pathCount++), shape.family, shape.overhead)),
                    this.now,
                ),
            )
        }
        out.maxPayload(peer, local).fold(
            known = { apply(association.handle(SctpEvent.PacketLimit(SctpPacketLimit.Bytes(it.toIntOrThrow())), this.now)) },
            unknown = {},
        )
        if (!started) {
            started = true
            apply(association.handle(SctpEvent.Associate, this.now))
        }
        while (!closed) {
            val command = inbox.tryReceive().getOrNull() ?: break
            try {
                onCommand(command)
            } catch (
                @Suppress("TooGenericExceptionCaught") threw: Throwable,
            ) {
                failCommand(command, null) // it is out of the queue, and whoever waits for its answer gets no other
                throw threw
            }
        }
        if (!closed) {
            val due = association.nextDeadline(this.now)
            if (due != null && due <= this.now) apply(association.handle(SctpEvent.TimerFired, this.now))
            afterEvent()
        }
        sendQueued(out)
        if (closed) return DatagramWake.Idle
        var wake = DatagramWake.Idle
        association.nextDeadline(this.now)?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
        return wake
    }

    // Strict emission order: a release is queued behind every send of the same bytes (see [OutboundItem]).
    private fun sendQueued(out: DatagramOutlet) {
        while (outbound.isNotEmpty()) {
            val item = outbound.first()
            if (item is OutboundItem.Send && out.put(peer, local, item.packet) == Put.Full) break
            outbound.removeFirst()
            item.packet.freeIfNeeded() // put copied it into the host's block
        }
    }

    private fun afterEvent() {
        if (closed) return
        releaseDrainedSenders()
        republishBufferedAmounts()
    }

    /** Begin a graceful association shutdown (RFC 4960 §9.2). No-op once the stack has closed. */
    public fun shutdown() {
        if (closed) return
        inbox.trySend(ShutdownCommand)
        wake()
    }

    // ── the drive loop (the only place association.handle is called) ──

    private fun onCommand(command: Command) {
        when (command) {
            is OpenCommand -> onOpenCommand(command)
            is SendCommand -> {
                // An association that shuts down takes no more messages (RFC 4960 section 9.2), and neither does one that has.
                if (association.state != SctpAssociationState.Established) {
                    failCommand(command, null)
                    return
                }
                // RFC 8841 §6 / RFC 8831 §6.6: a message larger than the peer will accept never reaches
                // the association. Gated HERE, before the ordering override and before `handle`, for the
                // same reason the override is resolved here — the peer's ceiling is drive-loop state.
                // A refusal fails only this send: nothing is queued, no TSN is assigned, the channel
                // stays open, and `sendMessage`'s `finally` frees whatever it allocated.
                val refusal = refuse(command.wireByteCount)
                if (refusal != null) {
                    command.deferred.completeExceptionally(MessageRefusedException(refusal))
                    return
                }
                // RFC 8832 §6: user data on a channel we opened is sent ORDERED until that channel is
                // confirmed, whatever ordering the channel was configured with. Ordered delivery is the
                // stronger guarantee, so an unordered channel is never violated by it — and it is what
                // keeps the DCEP OPEN first on the wire for the peer that requires it. Resolved HERE,
                // on the drive loop, because that is where the confirmation set is mutated; sendMessage
                // runs on the caller's coroutine and must not read it.
                val options =
                    if (command.options.streamId in unconfirmedOutbound) {
                        command.options.copy(delivery = DeliveryOrder.Ordered)
                    } else {
                        command.options
                    }
                val outputs = association.handle(SctpEvent.SendMessage(options, command.payload), now)
                try {
                    apply(outputs)
                } catch (
                    @Suppress("TooGenericExceptionCaught") threw: Throwable,
                ) {
                    command.deferred.completeExceptionally(sendFailed(MessageFate.NotAcknowledged, null))
                    throw threw
                }
                // Fast path: while the send buffer is shallow the caller is released immediately, so a
                // well-behaved sender still pipelines at full rate and never pays for the check. Only once
                // the association is genuinely behind does the caller park (released in releaseDrainedSenders).
                if (association.bufferedBytes <= highWaterBytes) {
                    command.deferred.complete(Unit)
                } else {
                    awaitingDrain.addLast(command)
                }
            }
            is CloseChannelCommand -> onCloseChannel(command.streamId)
            is MessageConsumedCommand -> apply(association.handle(SctpEvent.MessageConsumed(command.receipt), now))
            is PeerMessageLimitCommand -> peerMessageLimit = command.limit
            ShutdownCommand -> apply(association.handle(SctpEvent.Shutdown, now))
        }
    }

    /**
     * Why a message of [wireByteCount] bytes may not be sent, or null when it may (RFC 8841 §6).
     *
     * The `when` is the whole gate. Each arm names a ceiling **and** the reason it is that ceiling, so
     * two of them enforce the same 64 KiB and report different things — which is the point: "the peer
     * said nothing" and "the peer has not been heard from" are different situations with different fixes,
     * and a lone "too large" would make them indistinguishable.
     *
     * DCEP control messages do not come through here (see [sendOnStream], which reaches `handle`
     * directly): RFC 8832's OPEN/ACK are protocol, not user data, and are bounded by their own grammar.
     */
    private fun refuse(wireByteCount: Long): MessageRefusedReason? {
        val assumed = PeerMessageLimit.ASSUMED_DEFAULT_BYTES
        return when (val limit = peerMessageLimit) {
            PeerMessageLimit.Unlimited -> null
            is PeerMessageLimit.Advertised ->
                if (wireByteCount > limit.bytes) {
                    MessageRefusedReason.ExceedsAdvertisedLimit(wireByteCount, limit.bytes)
                } else {
                    null
                }
            PeerMessageLimit.AssumedDefault ->
                if (wireByteCount > assumed) MessageRefusedReason.ExceedsAssumedDefault(wireByteCount) else null
            PeerMessageLimit.NotYetNegotiated ->
                if (wireByteCount > assumed) MessageRefusedReason.PeerLimitUnknown(wireByteCount) else null
        }
    }

    // Release parked senders once the association has drained to the low-water mark. All-or-nothing on the
    // mark, not one-per-freed-byte: the hysteresis gap between the two marks is what stops a sender being
    // woken by every SACK only to re-park on its next message.
    private fun releaseDrainedSenders() {
        if (awaitingDrain.isEmpty() || association.bufferedBytes > lowWaterBytes) return
        while (awaitingDrain.isNotEmpty()) awaitingDrain.removeFirst().deferred.complete(Unit)
    }

    /**
     * Republish every open channel's `bufferedAmount` from the association's queue — once per drive-loop
     * item, which is exactly W3C's *"as of the last time the event loop started"*.
     *
     * Pushed from here rather than pulled by the gauge, because the association is only readable on this
     * coroutine. It is still a projection and not a counter: the number comes from the queue every time, so
     * a fragment leaving by a path nobody instrumented shows up here rather than drifting (S5).
     * `MutableStateFlow` drops an unchanged value, so an idle session publishes nothing.
     */
    private fun republishBufferedAmounts() {
        for ((streamId, connection) in channels) connection.publishBufferedAmount(association.bufferedAmount(streamId))
    }

    // Drop a locally closed channel and reset its outgoing stream — RFC 8831 §6.7's close. Only for a
    // channel still in the routing map: a second close(), or one racing the peer's own reset of the same
    // stream, must not put a duplicate request on the wire, and must never re-reset an id already recycled.
    private fun onCloseChannel(streamId: StreamId) {
        val known = channels.remove(streamId) != null
        forgetStream(streamId)
        if (known) resetOutgoing(setOf(streamId))
    }

    // Everything keyed by a stream id that does not survive its channel. `pendingInbound` above all: data
    // held for a stream id that is later RECYCLED would otherwise be flushed into the next, unrelated
    // channel that reuses the id.
    private fun forgetStream(streamId: StreamId) {
        unconfirmedOutbound -= streamId
        // Held data for a stream that is going away reaches no channel now, so this is its last reader —
        // of both the buffer and the window space it is holding.
        pendingInbound.remove(streamId)?.forEach { it.discard(this) }
    }

    private fun resetOutgoing(streams: Set<StreamId>) {
        apply(association.handle(SctpEvent.ResetStreams(StreamResetScope.Streams(streams)), now))
    }

    /**
     * An open has reached the drive loop. A negotiated id (RFC 8832 §5) is **reserved here** — before the
     * Established check can park the command — and that ordering is the point: the ledger entry exists
     * from this moment, so no later automatic allocation and no peer DCEP OPEN can take the id, whatever
     * order the dispatches happen in afterwards.
     *
     * Only collision refusals can be answered here. Whether the id fits the association's negotiated
     * stream count cannot be: there may be no association yet, and therefore no count. That check runs at
     * dispatch, which is also where the reservation is given back if it fails.
     */
    private fun onOpenCommand(command: OpenCommand) {
        when (association.state) {
            SctpAssociationState.ShutdownPending,
            SctpAssociationState.ShutdownSent,
            SctpAssociationState.ShutdownReceived,
            SctpAssociationState.ShutdownAckSent,
            -> return failCommand(command, null)
            else -> Unit // established, or on the way there
        }
        when (val identity = command.config.identity) {
            ChannelIdentity.InBand -> Unit
            is ChannelIdentity.Negotiated -> {
                val refusal = streamIds.claim(identity.id, ChannelProvenance.OutOfBand)
                if (refusal != null) {
                    refuseOpen(command, refusal)
                    return
                }
            }
        }
        if (association.state == SctpAssociationState.Established) {
            dispatchOpen(command)
        } else {
            pendingOpens.addLast(command)
        }
    }

    private fun dispatchOpen(command: OpenCommand) {
        when (val identity = command.config.identity) {
            ChannelIdentity.InBand -> dispatchInBandOpen(command)
            is ChannelIdentity.Negotiated -> dispatchNegotiatedOpen(command, identity.id)
        }
    }

    /**
     * A negotiated channel is usable the moment the association is: nothing is sent, nothing is awaited,
     * and the peer's half was created independently (RFC 8832 §5). All that is left is the range check
     * that [onOpenCommand] could not make.
     */
    private fun dispatchNegotiatedOpen(
        command: OpenCommand,
        id: StreamId,
    ) {
        val capacity = negotiatedStreams()
        if (!capacity.admits(id)) {
            // Give the reservation back, or the id is spent for the life of the association on an open
            // that never happened — and `allocate` would step over it forever.
            streamIds.relinquish(id)
            refuseOpen(command, DataChannelOpenRefusal.StreamIdOutsideNegotiatedRange(id, capacity))
            return
        }
        command.deferred.complete(registerChannel(id, command.config, ChannelProvenance.OutOfBand))
    }

    private fun dispatchInBandOpen(command: OpenCommand) {
        val streamId =
            when (val grant = streamIds.allocate(negotiatedStreams())) {
                is StreamIdGrant.Granted -> grant.id
                // Both refusals used to be the same line of code walking off the end of the id space, and
                // both used to be an exception thrown on this loop rather than an answer to the caller.
                is StreamIdGrant.NeedsMoreStreams -> {
                    when (val policy = streamGrowth) {
                        StreamGrowthPolicy.Fixed ->
                            refuseOpen(command, DataChannelOpenRefusal.StreamIdOutsideNegotiatedRange(grant.wanted, grant.capacity))
                        is StreamGrowthPolicy.AddStreams -> parkForCapacity(command, policy, grant)
                    }
                    return
                }
                StreamIdGrant.SpaceExhausted -> {
                    refuseOpen(command, DataChannelOpenRefusal.StreamIdSpaceExhausted)
                    return
                }
            }
        val connection = registerChannel(streamId, command.config, ChannelProvenance.LocalInBand)
        val open =
            DataChannelMessage.Open(
                channelType = channelTypeOf(command.config),
                priority = command.config.priority,
                reliabilityParameter = reliabilityParameterOf(command.config.reliability),
                label = command.config.label,
                protocol = command.config.protocol,
            )
        sendOnStream(
            streamId,
            PayloadProtocolId.WebRtcDcep,
            delivery = DeliveryOrder.Ordered,
            reliability = SctpReliability.Reliable,
            payload = open.encode(bufferFactory),
        )
        command.deferred.complete(connection)
    }

    // How many outgoing streams the association negotiated, as a plain count. `NotNegotiated` becomes zero
    // rather than an unbounded default: a capacity that does not exist admits no id, which is the honest
    // reading and is what makes the range check total without a nullable in the middle of it.
    private fun negotiatedStreams(): StreamCount =
        when (val capacity = outgoingCapacity) {
            OutgoingStreamCapacity.NotNegotiated -> StreamCount.None
            is OutgoingStreamCapacity.Negotiated -> capacity.streams
        }

    /**
     * Hold [command] until the association has grown, and — if it is the first to wait — ask the peer for
     * the streams (RFC 6525 §4.5). The ask is `max(policy increment, the shortfall)`: the configured batch
     * amortises the round trip, and the shortfall is the floor below which this very open would park again
     * on the next answer.
     *
     * Only the first waiter asks. §5.1.2 allows one outstanding reconfiguration request anyway, so a second
     * ask would either be merged by the association or queued behind the first; not making it is what keeps
     * the retry in `flushOpensAwaitingCapacity` from re-asking for capacity it is already waiting on.
     */
    private fun parkForCapacity(
        command: OpenCommand,
        policy: StreamGrowthPolicy.AddStreams,
        grant: StreamIdGrant.NeedsMoreStreams,
    ) {
        val first = opensAwaitingCapacity.isEmpty()
        opensAwaitingCapacity.addLast(command)
        if (!first) return
        val ask = if (policy.increment > grant.shortfall) policy.increment else grant.shortfall
        apply(association.handle(SctpEvent.RequestMoreOutgoingStreams(ask), now))
    }

    // An open that cannot be given a stream id fails its caller with the typed reason. It must complete the
    // deferred — an open left hanging suspends its caller for the life of the process, which is the same
    // leak tearDown exists to prevent on the other paths.
    private fun refuseOpen(
        command: OpenCommand,
        refusal: DataChannelOpenRefusal,
    ) {
        command.deferred.completeExceptionally(DataChannelOpenRefusedException(refusal))
    }

    private fun apply(outputs: List<SctpOutput>) {
        for (output in outputs) {
            when (output) {
                // Both kinds of Transmit are queued the same way and released the same way — the driver's
                // job is identical for a control packet and for a view of a retransmission-queue entry.
                // What differs is what the release *does*, and that is settled by the buffer the
                // association chose to hand over, which is the whole point of the split: the driver never
                // has to decide, and cannot decide wrongly.
                //
                // No extra `slice()` here. Each Transmit already carries its own independent view, and a
                // slice taken to survive the async hand-off is a reference nobody balances — the pooled-
                // chunk pin CLAUDE.md records under "send does not consume".
                is SctpOutput.Transmit -> {
                    output.packet.position(0)
                    enqueue(OutboundItem.Send(output.packet))
                }
                // Ordered behind every Send already queued, which is what makes freeing these safe at all.
                is SctpOutput.ReclaimRetained -> enqueue(OutboundItem.Release(output.packet))
                is SctpOutput.StateChanged -> onStateChanged(output.state)
                is SctpOutput.OutgoingCapacityChanged -> {
                    outgoingCapacity = output.capacity
                    capacityGrew = true
                }
                is SctpOutput.OutgoingStreamsAdded -> onOutgoingStreamsAdded(output.outcome)
                is SctpOutput.MessageReceived -> onMessage(output)
                is SctpOutput.Aborted -> tearDown(output.reason)
                // The association survived the peer's restart, but every channel on it did not: the peer
                // has forgotten each stream, so continuing would be a lie. Tear down with a typed reason
                // and let the session renegotiate (RFC 4960 §5.2.4 action A — see SctpOutput.PeerRestarted).
                SctpOutput.PeerRestarted -> tearDown(SctpFailureReason.PeerRestarted)
                is SctpOutput.IncomingStreamsReset -> onIncomingStreamsReset(output.scope)
                is SctpOutput.OutgoingStreamsReset -> onOutgoingStreamsReset(output.scope, output.outcome)
                // An observation the association has already applied — nothing here has to act on it. It
                // is recorded so a fixture and the session layer can see a black-holed MTU, which is
                // otherwise indistinguishable from a peer that stopped acknowledging.
                is SctpOutput.PathMtuChanged -> onPathMtuChanged(output)
            }
        }
        flushReciprocalResets()
        flushOpensAwaitingCapacity()
    }

    // Retry every open parked for want of stream ids, now that the association has more. A retry that still
    // finds none re-parks — and, being the first to park again, issues the next request — so a peer that
    // grants less than was asked for converges rather than spinning.
    private fun flushOpensAwaitingCapacity() {
        if (!capacityGrew) return
        capacityGrew = false
        val waiting = opensAwaitingCapacity.toList()
        // Cleared BEFORE re-dispatching, so a re-park starts from an empty queue and reads as the first
        // one — the same discipline flushReciprocalResets uses for the same re-entrancy reason.
        opensAwaitingCapacity.clear()
        for (command in waiting) dispatchOpen(command)
    }

    // The growth request came back refused, so every open waiting on it is answered with what the peer
    // said. `Performed` is not handled here: the capacity change that came with it already released them.
    private fun onOutgoingStreamsAdded(outcome: StreamAddOutcome) {
        when (outcome) {
            StreamAddOutcome.Performed -> Unit
            is StreamAddOutcome.NotAdded -> {
                val waiting = opensAwaitingCapacity.toList()
                opensAwaitingCapacity.clear()
                for (command in waiting) refuseOpen(command, DataChannelOpenRefusal.PeerWouldNotAddStreams(outcome))
            }
        }
    }

    // `outbound` is UNLIMITED so this only fails once it is CLOSED — i.e. the stack has torn down and the
    // writer will never run again, which makes this call the item's last reader. Dropping the failure (the
    // shape the send path had before) would leak the packet on every teardown race.
    private fun enqueue(item: OutboundItem) {
        if (linkGone) item.packet.freeIfNeeded() else outbound.addLast(item)
    }

    // The peer closed one or more data channels (RFC 8831 §6.7). Close our side, and reset our own
    // outgoing half in return — but only for a channel we still had open. A reset for a stream we already
    // closed is the peer *answering* our close, and reciprocating there would bounce resets forever.
    private fun onIncomingStreamsReset(scope: StreamResetScope) {
        for (streamId in scope.resolve()) {
            val connection = channels.remove(streamId)
            forgetStream(streamId)
            if (connection != null) {
                connection.closeLocal()
                reciprocalResets += streamId
            }
            streamIds.noteResetHalf(streamId, ResetHalf.Peers)
        }
    }

    private fun onOutgoingStreamsReset(
        scope: StreamResetScope,
        outcome: StreamResetOutcome,
    ) {
        for (streamId in scope.resolve()) {
            when (outcome) {
                StreamResetOutcome.Performed -> streamIds.noteResetHalf(streamId, ResetHalf.Ours)
                // The peer refused, or cannot reset at all. It still holds SSN state for the stream, so the
                // channel is closed locally (already done) but the id is spent for the rest of the session.
                is StreamResetOutcome.Refused, StreamResetOutcome.Unsupported -> streamIds.burn(streamId)
            }
        }
    }

    private fun flushReciprocalResets() {
        if (reciprocalResets.isEmpty()) return
        val streams = reciprocalResets.toSet()
        // Cleared BEFORE re-entering the association, so the outputs that reset produces (and the apply()
        // nested inside this one) start from an empty scratch set rather than re-issuing these ids.
        reciprocalResets.clear()
        resetOutgoing(streams)
    }

    // The concrete stream ids a scope names here: "all streams" means every channel still open plus every
    // one already half-closed, since both are ids whose reset bookkeeping is still live.
    private fun StreamResetScope.resolve(): Collection<StreamId> =
        when (this) {
            StreamResetScope.AllStreams -> channels.keys + streamIds.liveIds
            is StreamResetScope.Streams -> ids
        }

    private fun onPathMtuChanged(change: SctpOutput.PathMtuChanged) {
        pathMtuHistory.addLast(change)
        while (pathMtuHistory.size > MAX_PATH_MTU_HISTORY) pathMtuHistory.removeFirst()
    }

    private fun onStateChanged(state: SctpAssociationState) {
        _state.value = state
        if (state == SctpAssociationState.Established) {
            while (pendingOpens.isNotEmpty()) dispatchOpen(pendingOpens.removeFirst())
        }
        if (state == SctpAssociationState.Closed) {
            // An association that failed has said so before ([SctpOutput.Aborted]). This one has shut down, for which every message was
            // acknowledged first.
            while (awaitingDrain.isNotEmpty()) awaitingDrain.removeFirst().deferred.complete(Unit)
            tearDown(null)
        }
    }

    private fun onMessage(message: SctpOutput.MessageReceived) {
        // "…the DATA_CHANNEL_ACK message OR ANY OTHER MESSAGE has been received on a data channel"
        // (RFC 8832 §6) — so anything inbound on the stream confirms it, not the ACK alone. A peer that
        // never ACKs but replies with user data still releases us; one that answers nothing keeps us on
        // ordered delivery forever, which is a safe degradation rather than a stall.
        unconfirmedOutbound -= message.streamId
        if (message.payloadProtocolId == PayloadProtocolId.WebRtcDcep) {
            // A DCEP message is decoded and acted on inside this call and nothing keeps a view of it, so
            // this is its last reader. The reassembly copy it rides in came from SctpConfig.bufferFactory
            // like any other (MessageReceived.payload is a transfer), and DCEP is the one class of message
            // no application ever sees — which is exactly why nothing else could free it. Its bytes were
            // charged to the receive window like every other message's, so the release gives both back.
            try {
                onDcep(message)
            } finally {
                relinquish(message.payload, message.receipt)
            }
            return
        }
        val delivery =
            when (val inbound = payloadFor(message)) {
                is InboundMessage.Discarded -> {
                    // The buffer and the window space are already given back by payloadFor; a discarded
                    // message is never delivered, and never fabricated into an empty one either. Counted so
                    // a fixture — and, once the session layer carries it, a SessionDiagnostic — can see it.
                    discardedInbound += 1
                    return
                }
                is InboundMessage.Deliver -> inbound.delivery
            }
        val connection = channels[message.streamId]
        if (connection != null) {
            connection.deliver(delivery)
        } else {
            // User data (an unordered first message) beat its ordered DCEP OPEN — hold it, bounded, until
            // the OPEN registers the channel; drop beyond the cap (a peer sending data on a stream it
            // never OPENs). Dropping means releasing AND crediting: past the cap this is the last reader.
            val queue = pendingInbound.getOrPut(message.streamId) { ArrayDeque() }
            if (queue.size < MAX_PENDING_INBOUND) queue.addLast(delivery) else delivery.discard(this)
        }
    }

    /**
     * Hand one message's reassembly buffer and its receive-window charge back together (RFC 4960 §3.3.2).
     *
     * The pairing is the point — see [InboundDelivery]. This is the shape used where the message never
     * becomes an [InboundDelivery] at all: DCEP, which no application sees, and the two decode paths in
     * [payloadFor] that consume the buffer before a delivery exists.
     */
    private fun relinquish(
        buffer: ReadBuffer,
        receipt: DeliveryReceipt,
    ) {
        buffer.freeIfNeeded()
        creditDelivery(receipt)
    }

    /**
     * Tell the association the upper layer has finished with a delivered message.
     *
     * Posted rather than applied, even from the drive loop itself: `association.handle` is only ever called
     * from one place, and a credit emitted from inside `apply` — which is where most of these come from —
     * would re-enter it mid-output-list. The window-reopening SACK it can produce then rides out as an
     * ordinary drive-loop item, behind the packets already queued. Best-effort on a torn-down stack, where
     * `association.close()` has already dropped every outstanding charge.
     */
    internal fun creditDelivery(receipt: DeliveryReceipt) {
        if (closed) return
        inbox.trySend(MessageConsumedCommand(receipt))
        wake()
    }

    private fun onDcep(message: SctpOutput.MessageReceived) {
        when (val decoded = (DataChannelMessage.decode(message.payload) as? DataChannelDecodeResult.Success)?.message) {
            is DataChannelMessage.Open -> {
                when (val admission = admitInboundOpen(message.streamId)) {
                    InboundOpenAdmission.Admit -> {
                        streamIds.adoptPeerOpen(message.streamId)
                        registerChannel(message.streamId, configOf(decoded), ChannelProvenance.PeerInBand)
                    }
                    is InboundOpenAdmission.Decline -> declinedOpens[admission.reason] = declinedInboundOpens(admission.reason) + 1
                }
                // Always ACK a (re-)OPEN so a peer whose ACK was lost converges.
                sendOnStream(
                    message.streamId,
                    PayloadProtocolId.WebRtcDcep,
                    delivery = DeliveryOrder.Ordered,
                    reliability = SctpReliability.Reliable,
                    payload = DataChannelMessage.Ack.encode(bufferFactory),
                )
            }
            DataChannelMessage.Ack -> Unit // our channel is already usable optimistically; ACK just confirms
            null -> Unit
        }
    }

    /**
     * Whether a peer's DCEP OPEN may register a channel on [streamId] (RFC 8832 §6).
     *
     * The third refusal is the one that could not be expressed before. `streamIsPeerParity(id) && id !in
     * channels` is TRUE for an id the application reserved out of band but has not yet registered, so the
     * peer's stray OPEN would take it, publish an in-band channel on `accept`, and the application's own
     * negotiated open would then fail `StreamIdInUse` for a reason nothing reported. The ledger is what
     * can see that reservation; the routing map cannot, because a reserved channel is not in it yet.
     */
    private fun admitInboundOpen(streamId: StreamId): InboundOpenAdmission =
        when {
            streamIds.parityOf(streamId) == StreamParity.Ours -> InboundOpenAdmission.Decline(InboundOpenDecline.OurParity)
            // The ledger is asked BEFORE the routing map, because it is the only one that can see an id
            // the application has reserved but whose channel has not been dispatched yet — and because
            // "the application owns this id" is a sharper answer than "something is already here" even
            // once it has been.
            (streamIds.stateOf(streamId) as? StreamIdState.Claimed)?.origin == ChannelProvenance.OutOfBand ->
                InboundOpenAdmission.Decline(InboundOpenDecline.ReservedOutOfBand)
            streamId in channels -> InboundOpenAdmission.Decline(InboundOpenDecline.AlreadyOpen)
            else -> InboundOpenAdmission.Admit
        }

    /**
     * Register a channel on [streamId]. [provenance] decides the two things that used to be independent
     * Booleans: whether the channel is published to `accept`, and whether user data on it is forced
     * ordered until the peer answers (RFC 8832 §6). Only a channel WE opened in band is both unpublished
     * and force-ordered, and only a peer-opened one is published — a combination two flags could express
     * wrongly and this cannot.
     */
    private fun registerChannel(
        streamId: StreamId,
        config: DataChannelConfig,
        provenance: ChannelProvenance,
    ): DataChannelConnection {
        val connection = DataChannelConnection(streamId, config, this)
        channels[streamId] = connection
        if (provenance == ChannelProvenance.LocalInBand) unconfirmedOutbound += streamId
        // Flush any user data that arrived before this registration, in arrival order. Each carries its own
        // receipt onward, so the credit still happens where the application finishes with it.
        pendingInbound.remove(streamId)?.forEach { held -> connection.deliver(held) }
        when (provenance) {
            ChannelProvenance.PeerInBand -> accepted.trySend(connection)
            // Nothing is sent or expected out of band, so there is no DCEP OPEN to keep first on the wire
            // and nobody to publish it to — the application that named the id already holds the channel.
            ChannelProvenance.LocalInBand, ChannelProvenance.OutOfBand -> Unit
        }
        return connection
    }

    // Called by a DataChannelConnection.send — routes one user message through the association.
    internal suspend fun sendMessage(
        streamId: StreamId,
        config: DataChannelConfig,
        message: DataChannelPayload,
    ) {
        // The wire form of the message, and whether WE allocated it (and therefore owe it a release).
        // A Text is always encoded here — one UTF-8 encode per send, with the stack's injected factory,
        // so no caller has to allocate to send a string. A Binary is the application's own buffer and is
        // borrowed, never freed here.
        // The size the RFC 8841 §6 gate measures, taken from the MESSAGE rather than from its encoding:
        // an empty one rides a marker byte the peer's ceiling does not count, and this is the same number
        // a caller can pre-check with `DataChannelPayload.wireByteCount`. That it equals what the encoder
        // actually wrote for a Text is asserted, not assumed — see Utf8ByteCountTest. Read BEFORE the
        // encode, because it is also what sizes the encode's buffer exactly.
        val wireByteCount = message.wireByteCount

        val encoded: ReadBuffer
        val encodedIsOurs: Boolean
        when (message) {
            is DataChannelPayload.Binary -> {
                encoded = message.bytes
                encodedIsOurs = false
            }
            is DataChannelPayload.Text -> {
                encoded = encodeUtf8(message.text, wireByteCount)
                encodedIsOurs = true
            }
        }
        val empty = encoded.remaining() == 0
        val ppid =
            when (message) {
                is DataChannelPayload.Binary ->
                    if (empty) PayloadProtocolId.WebRtcBinaryEmpty else PayloadProtocolId.WebRtcBinary
                is DataChannelPayload.Text ->
                    if (empty) PayloadProtocolId.WebRtcStringEmpty else PayloadProtocolId.WebRtcString
            }
        // SCTP DATA must carry ≥ 1 byte; an empty application message rides a single 0x00 with an
        // empty-marker PPID (RFC 8831 §6.6), stripped back to empty on delivery.
        val payload = if (empty) singleZeroByte() else encoded
        val deferred = CompletableDeferred<Unit>()
        val options = SctpSendOptions(streamId, ppid, delivery = config.delivery, reliability = config.reliability)
        try {
            if (!offer(SendCommand(options, payload, wireByteCount, deferred))) throw notSent()
            deferred.await()
        } finally {
            // By the time the deferred settles — completed or failed — the association has either encoded
            // the payload into its wire packets or never accepted it, and holds no view of it either way.
            // Release only what this function allocated: the marker byte, and a Text's encoding. A Binary's
            // buffer belongs to the application.
            if (empty) payload.freeIfNeeded()
            if (encodedIsOurs && !empty) encoded.freeIfNeeded()
        }
    }

    /**
     * Send [payload] on [streamId] under a caller-chosen [ppid], bypassing [DataChannelPayload] entirely.
     * [payload] is borrowed for the call and remains the caller's, exactly as a [DataChannelPayload.Binary]
     * buffer is.
     *
     * Exists for one reason, and is `internal` because of it: a `WebRTC String` carrying bytes that are
     * **not** valid UTF-8 is unconstructible through the public API — that is precisely what
     * [DataChannelPayload.Text] holding characters buys — so the receive-side reject path in [payloadFor]
     * has no other way to be reached. A fixture standing in for a non-conforming peer is the only caller;
     * nothing in production sends through here.
     */
    internal suspend fun sendUnencoded(
        streamId: StreamId,
        ppid: PayloadProtocolId,
        config: DataChannelConfig,
        payload: ReadBuffer,
    ) {
        val options = SctpSendOptions(streamId, ppid, delivery = config.delivery, reliability = config.reliability)
        val deferred = CompletableDeferred<Unit>()
        // No `DataChannelPayload` to ask, so the buffer IS the message here — which is exact, since this
        // seam never carries the empty-message marker. It is still gated: a fixture standing in for a
        // non-conforming peer must not be able to walk around the peer's ceiling either.
        post(SendCommand(options, payload, payload.remaining().toLong(), deferred))
        deferred.await()
    }

    /**
     * UTF-8 encode a text message with the stack's injected factory (directive #6 — no ambient allocator),
     * sized to [sizeBytes] — the caller's already-computed `DataChannelPayload.wireByteCount`.
     *
     * Taking the size rather than deriving one is what makes this exact. It sized itself
     * `text.length * maxBytesPerChar` — **four times** the char count — and then hid the excess behind
     * `setLimit` rather than returning it, so a 64 KiB text message took a 256 KiB chunk to send 64 KiB.
     * On a pooled factory that is the chunk size the pool actually hands out, held for the whole send.
     *
     * Safe because `wireByteCount` and [Utf8.Lenient] agree **exactly**, on every target, which
     * `Utf8ByteCountTest` asserts against the encoder itself. That is stronger than what this could claim
     * before buffer 6.30.0, when the best available was "never under-states": `writeText` threw on the
     * JVM for an unpaired surrogate where a `TextEncoder`-backed target substituted U+FFFD, so a text
     * message carrying one — reachable from any application `send(Text(…))` — failed the send on one
     * platform and succeeded on another. [Utf8.Lenient] substitutes everywhere, so all four targets now
     * put the same bytes on the wire, and the allocation is exact rather than merely sufficient.
     */
    private fun encodeUtf8(
        text: CharSequence,
        sizeBytes: Long,
    ): ReadBuffer {
        if (text.isEmpty()) return ReadBuffer.EMPTY_BUFFER
        val scratch = bufferFactory.allocate(sizeBytes.toInt().bytes, ByteOrder.BIG_ENDIAN)
        scratch.writeText(text, Utf8.Lenient)
        // `resetForRead` is flip — limit becomes the position the write left — so the exact agreement
        // above is what makes the buffer's window the encoded text and nothing else. No trailing
        // `setLimit` is needed to trim an over-allocation, because there no longer is one.
        scratch.resetForRead()
        return scratch
    }

    /**
     * The typed message a received PPID denotes (RFC 8831 §6.6), taking ownership of [message]'s buffer
     * **and** of its receive-window charge.
     *
     * Both duties are discharged in the same three lines wherever the buffer stops being a buffer: the
     * empty marker's byte and a decoded string's bytes are released here, and their window space goes back
     * with them (see [relinquish]). What comes out the other side either still owes a receipt
     * ([InboundDelivery.Metered]) or does not ([InboundDelivery.Unmetered]) — and no third state, where
     * the buffer is gone and the charge is still standing, is expressible.
     *
     * The deprecated "partial" PPIDs 54/55 map to their complete counterparts: they exist only for
     * pre-RFC-8831 implementations that fragmented above SCTP, and our reassembly has already delivered a
     * whole message by the time this is reached, so treating them as a final fragment is what they mean
     * here. An unrecognised PPID is delivered as [DataChannelPayload.Binary] rather than dropped — a peer
     * using a PPID we do not model still sent bytes the application may understand.
     */
    private fun payloadFor(message: SctpOutput.MessageReceived): InboundMessage {
        val ppid = message.payloadProtocolId
        val buffer = message.payload
        // The empty markers carry one 0x00 that is stripped back to nothing. That byte is still a
        // reassembly buffer, so it is released here rather than merely dropped on the floor — and the
        // window space it was holding is returned with it, which is what leaves the payload Unmetered.
        if (isEmptyPpid(ppid)) {
            relinquish(buffer, message.receipt)
            val emptyPayload =
                if (ppid == PayloadProtocolId.WebRtcStringEmpty) {
                    DataChannelPayload.Text("")
                } else {
                    DataChannelPayload.Binary(ReadBuffer.EMPTY_BUFFER)
                }
            return InboundMessage.Deliver(InboundDelivery.Unmetered(emptyPayload))
        }
        val isText = ppid == PayloadProtocolId.WebRtcString || ppid == PayloadProtocolId.WebRtcStringPartial
        // A Binary's buffer IS the reassembly copy and travels to the application, so its charge travels
        // with it and is credited when the collector is done.
        if (!isText) return InboundMessage.Deliver(InboundDelivery.Metered(DataChannelPayload.Binary(buffer), message.receipt))

        // RFC 8831 §6.6 requires a string message to be UTF-8, but a peer is not obliged to be correct.
        // Decoding is the only place this stack parses attacker-supplied bytes into a higher type, so a
        // failure is contained here and reported as a typed discard — never a throw into the drive loop
        // (T0 discipline), which would take the whole association down with it. [Utf8.Checked] makes that
        // containment structural: the malformed case is a `when` arm, so it cannot be lost the way a
        // `catch (Throwable)` could quietly stop matching if the decoder's failure mode changed.
        //
        // Either way the buffer is spent here: a decoded Text owns no buffer, and a malformed one is
        // dropped. So both arms relinquish, and what they hand on is Unmetered.
        val decoded = buffer.readText(buffer.remaining(), Utf8.Checked)
        relinquish(buffer, message.receipt)
        return when (decoded) {
            is DecodedText.Text -> InboundMessage.Deliver(InboundDelivery.Unmetered(DataChannelPayload.Text(decoded.value)))
            is DecodedText.Malformed -> InboundMessage.Discarded(InboundDiscardReason.MalformedUtf8)
        }
    }

    // Post a channel-close so the drive loop drops it from the routing map (called by Connection.close);
    // best-effort — a closed stack has already dropped every channel.
    internal fun closeChannel(streamId: StreamId) {
        if (closed) return
        inbox.trySend(CloseChannelCommand(streamId))
        wake()
    }

    // The DCEP OPEN/ACK path. [payload] is the stack's own encoding, not an application buffer, and the
    // association only BORROWS it for the duration of `handle` — every fragment is encoded into its wire
    // packet before that call returns (see SctpAssociation.fragment). So this is its last reader.
    private fun sendOnStream(
        streamId: StreamId,
        ppid: PayloadProtocolId,
        delivery: DeliveryOrder,
        reliability: SctpReliability,
        payload: ReadBuffer,
    ) {
        // RFC 8832's OPEN and ACK are this stack's own traffic on the application's stream, so they are
        // queued and retransmitted like anything else and are deliberately NOT counted by `bufferedAmount`
        // — see SendOrigin. This is the only place in the module that says Control.
        val options =
            SctpSendOptions(streamId, ppid, delivery = delivery, reliability = reliability, origin = SendOrigin.Control)
        try {
            apply(association.handle(SctpEvent.SendMessage(options, payload), now))
        } finally {
            payload.freeIfNeeded()
        }
    }

    // Tear the stack down exactly once (transport close or a received/failed association ABORT). Beyond
    // closing the streams and I/O channels, it MUST complete every outstanding command deferred
    // exceptionally — otherwise an open()/send()/shutdown() awaiting a command that will now never be
    // processed suspends its caller coroutine forever (the leak the review caught).
    private fun tearDown(reason: SctpFailureReason?) {
        if (closed) return
        life = Life.Over(reason)
        val cause = over(reason)
        for (connection in channels.values) connection.closeLocal()
        channels.clear()
        // Data that never reached a channel — its stream was never OPENed, so no application has a
        // reference to it and this is its last reader. Anything already `deliver`ed is deliberately NOT
        // touched: closing a channel's flow still emits what is buffered in it, so those messages are the
        // application's (see DataChannelConnection.receive), and draining them here would steal them.
        for (queue in pendingInbound.values) {
            for (held in queue) held.discard(this)
        }
        pendingInbound.clear()
        unconfirmedOutbound.clear()
        streamIds.clear()
        reciprocalResets.clear()
        for (command in pendingOpens) command.deferred.completeExceptionally(cause)
        pendingOpens.clear()
        // …and the ones waiting on a stream-count increase that will now never be answered. Same leak,
        // different queue: a caller suspended on an open the drive loop will never reach stays suspended.
        for (command in opensAwaitingCapacity) command.deferred.completeExceptionally(cause)
        opensAwaitingCapacity.clear()
        accepted.close()
        // Everything the association still owns — the retransmission queue, unsent messages, the retained
        // COOKIE ECHO, the reassembly state. Queued rather than freed on the spot, and queued BEFORE the
        // close: the writer is still the only thing allowed to release, so these land behind any send of
        // the same bytes exactly as they do mid-session. Closing then ends the writer once it has drained.
        for (output in association.close()) {
            if (output is SctpOutput.ReclaimRetained) enqueue(OutboundItem.Release(output.packet))
        }
        // What is queued keeps its order and goes out in the flush that ends this turn (an ABORT is among it), unless the link is gone.
        if (linkGone) while (outbound.isNotEmpty()) outbound.removeFirst().packet.freeIfNeeded()
        inbox.close()
        // Fail every command still queued (and thus every caller suspended on its deferred), and release
        // every packet still queued. Closing the inbox does not free what is sitting in it, and an
        // Inbound item is a transfer whose reader — the drive loop — will now never run, so this drain is
        // its last reader (see [releaseReceived]). Draining after `inbox.close()` is what makes that safe:
        // the close is what guarantees no producer can enqueue behind us.
        while (true) {
            val command = inbox.tryReceive().getOrNull() ?: break
            failCommand(command, reason)
        }
        // …and every sender parked by backpressure. These are NOT in the inbox — their command was already
        // processed and their message queued; only the resume is outstanding. A tearDown that drained just
        // the inbox would leave them suspended forever on an association that will never drain again,
        // which is the same leak the review caught on the command path (directive: no unbounded suspension).
        while (awaitingDrain.isNotEmpty()) {
            awaitingDrain.removeFirst().deferred.completeExceptionally(sendFailed(MessageFate.NotAcknowledged, reason))
        }
    }

    /** What a message is told that was never given to the association. */
    internal fun notSent(): SendFailedException = sendFailed(MessageFate.NotSent, endReason)

    private fun failCommand(
        command: Command,
        reason: SctpFailureReason?,
    ) {
        when (command) {
            is OpenCommand -> command.deferred.completeExceptionally(over(reason))
            is SendCommand -> command.deferred.completeExceptionally(sendFailed(MessageFate.NotSent, reason))
            // A credit that never reaches the association is not a lost resource: `association.close()`
            // drops every outstanding charge whole, so the window it would have reopened no longer exists.
            is CloseChannelCommand,
            is PeerMessageLimitCommand,
            is MessageConsumedCommand,
            ShutdownCommand,
            -> Unit
        }
    }

    private fun singleZeroByte(): ReadBuffer {
        val buf = bufferFactory.allocate(1.bytes, ByteOrder.BIG_ENDIAN)
        buf.writeByte(0)
        buf.resetForRead()
        buf.setLimit(1)
        return buf
    }

    private fun isEmptyPpid(ppid: PayloadProtocolId): Boolean =
        ppid == PayloadProtocolId.WebRtcStringEmpty || ppid == PayloadProtocolId.WebRtcBinaryEmpty

    private fun channelTypeOf(config: DataChannelConfig): ChannelType =
        ChannelType.of(
            ordered = config.delivery == DeliveryOrder.Ordered,
            reliability =
                when (config.reliability) {
                    SctpReliability.Reliable -> Reliability.Reliable
                    is SctpReliability.MaxRetransmits -> Reliability.PartialReliableRetransmit
                    is SctpReliability.MaxLifetime -> Reliability.PartialReliableTimed
                },
        )

    private fun reliabilityParameterOf(reliability: SctpReliability): UInt =
        when (reliability) {
            SctpReliability.Reliable -> 0u
            is SctpReliability.MaxRetransmits -> reliability.maxRetransmits.toUInt()
            is SctpReliability.MaxLifetime -> reliability.maxLifetime.inWholeMilliseconds.toUInt()
        }

    private fun configOf(open: DataChannelMessage.Open): DataChannelConfig =
        DataChannelConfig(
            label = open.label,
            protocol = open.protocol,
            delivery = if (open.channelType.ordered) DeliveryOrder.Ordered else DeliveryOrder.Unordered,
            reliability =
                when (open.channelType.reliability) {
                    Reliability.Reliable -> SctpReliability.Reliable
                    Reliability.PartialReliableRetransmit -> SctpReliability.MaxRetransmits(open.reliabilityParameter.toInt())
                    Reliability.PartialReliableTimed ->
                        SctpReliability.MaxLifetime(open.reliabilityParameter.toLong().milliseconds)
                    is Reliability.Unknown -> SctpReliability.Reliable
                },
            priority = open.priority,
        )

    // ── driver plumbing ──

    /**
     * One unit of ordered outgoing work. A release is an item rather than something the drive loop does
     * inline because the two must not be reordered against each other: the association hands back a
     * retransmission-queue packet the moment it is acked, and a [Send] of that same packet may still be
     * sitting in this queue. Both here, FIFO, one consumer — and the hazard is structural rather than
     * something each call site has to remember.
     */
    private sealed interface OutboundItem {
        val packet: ReadBuffer

        /** Put [packet] on the wire, then release it — the driver is its last reader either way. */
        class Send(
            override val packet: ReadBuffer,
        ) : OutboundItem

        /** Release [packet]: bytes the association has finished retransmitting from. */
        class Release(
            override val packet: ReadBuffer,
        ) : OutboundItem
    }

    private companion object {
        // Cap on user messages buffered per stream before its DCEP OPEN arrives — bounds a peer that
        // sends data on a stream it never OPENs (see pendingInbound / onMessage).
        private const val MAX_PENDING_INBOUND = 64

        // How many RFC 8899 ceiling changes stay observable. A search converges in a handful of probes,
        // so this holds several whole searches while staying bounded on a session that lives for days.
        private const val MAX_PATH_MTU_HISTORY = 32
    }
}

// The commands consumer coroutines hand to the drive loop (so association.handle is single-threaded).
internal sealed interface Command

internal class OpenCommand(
    val config: DataChannelConfig,
    val deferred: CompletableDeferred<DataChannelConnection>,
) : Command

/**
 * One user message on its way to the association.
 *
 * [wireByteCount] rides along rather than being re-derived on the drive loop, and it is deliberately not
 * `payload.remaining()`: an EMPTY message travels as RFC 8831 §6.6's single `0x00` marker byte, so the
 * buffer's own length would say one where the message is zero. It is the *message's* size — what
 * `a=max-message-size` bounds — measured once, by the caller, from the payload it was handed.
 */
internal class SendCommand(
    val options: SctpSendOptions,
    val payload: ReadBuffer,
    val wireByteCount: Long,
    val deferred: CompletableDeferred<Unit>,
) : Command

internal class CloseChannelCommand(
    val streamId: StreamId,
) : Command

/** The peer's `a=max-message-size` (RFC 8841 §6), delivered to the drive loop that gates sends on it. */
internal class PeerMessageLimitCommand(
    val limit: PeerMessageLimit,
) : Command

/**
 * The upper layer finished with a delivered message — return its receive-window space (RFC 4960 §3.3.2).
 *
 * A command like every other input, so `association.handle` stays called from exactly one place: most of
 * these originate inside `apply`, and applying them there would re-enter it mid-output-list.
 */
internal class MessageConsumedCommand(
    val receipt: DeliveryReceipt,
) : Command

internal data object ShutdownCommand : Command

/**
 * Which direction of a data channel's two-sided close (RFC 8831 §6.7) has been reset. An enum rather
 * than a sealed hierarchy because neither case carries data — the identity of the half *is* the whole
 * fact — and rather than a `Boolean`, because `ourHalfDone = true` at a call site reads as a flag while
 * a half that has *landed* is one of two named things.
 */
internal enum class ResetHalf {
    /** Our outgoing stream reset completed — the peer acknowledged it. */
    Ours,

    /** The peer reset its outgoing stream, which is our incoming half. */
    Peers,
}

/**
 * What one received DATA message decoded to: a delivery to route, or a typed refusal.
 *
 * Decoding a `WebRTC String` is the only place this stack turns attacker-supplied bytes into a higher
 * type, so it is the only place that can fail — and it must fail as a value, not as a throw into the
 * serialized drive loop, which would take the association down with it (T0 discipline).
 */
internal sealed interface InboundMessage {
    data class Deliver(
        val delivery: InboundDelivery,
    ) : InboundMessage

    data class Discarded(
        val reason: InboundDiscardReason,
    ) : InboundMessage
}

/**
 * Whether a peer's DCEP OPEN may register a channel here (RFC 8832 §6). A sealed decision rather than the
 * two-predicate `if` it replaces, because the third case — an id the application reserved out of band —
 * is invisible to both of those predicates and was therefore silently admitted.
 */
internal sealed interface InboundOpenAdmission {
    /** Register the channel and publish it on `accept`. */
    data object Admit : InboundOpenAdmission

    /** Do not register it; [reason] says why. The OPEN is still acknowledged, so a lost ACK converges. */
    data class Decline(
        val reason: InboundOpenDecline,
    ) : InboundOpenAdmission
}

/** Why a peer's DCEP OPEN was not registered. */
internal sealed interface InboundOpenDecline {
    /**
     * The id is of **our** parity (RFC 8832 §6), so it is not the peer's to open on. Admitting it would
     * let a misbehaving or duplicated peer OPEN overwrite a local channel.
     */
    data object OurParity : InboundOpenDecline

    /** A channel is already registered here — the ordinary retransmitted-OPEN case. */
    data object AlreadyOpen : InboundOpenDecline

    /**
     * The application reserved this id for a negotiated channel (RFC 8832 §5) and has not registered it
     * yet, so neither the parity test nor the routing map can see it. Admitting the OPEN would publish an
     * in-band channel on `accept` for a stream the application already owns, and the application's own
     * open would then fail as "in use" for a reason nothing reported.
     */
    data object ReservedOutOfBand : InboundOpenDecline
}

/** Why a received message could not be delivered. */
internal sealed interface InboundDiscardReason {
    /** PPID said `WebRTC String`, but the bytes are not valid UTF-8 (RFC 8831 §6.6 requires they are). */
    data object MalformedUtf8 : InboundDiscardReason
}

/**
 * One inbound message on its way to an application, and whether the association's receive window is still
 * holding space for it.
 *
 * Two duties travel with a received message and they are easy to separate by accident: the reassembly
 * buffer has to be released, and the [DeliveryReceipt] has to go back (RFC 4960 §3.3.2). They are
 * discharged at six different places in this file — delivered, held for an unopened stream, dropped past
 * the hold cap, dropped when the stream is forgotten, dropped at teardown, and consumed by the collector —
 * and forgetting the credit at any one of them shrinks the advertised window permanently, with nothing
 * observable until a long session stalls.
 *
 * So [discard] does **both**, and is the only way a message that nobody consumes leaves this stack.
 * Forgetting the credit now means forgetting the release, and an unreleased reassembly buffer is caught by
 * the `assertPoolDrained` gate the seam-ownership fixtures already run. An invisible bug class becomes one
 * an existing gate catches.
 */
internal sealed interface InboundDelivery {
    val payload: DataChannelPayload

    /** Charged to the association's receive window; [receipt] has to go back exactly once. */
    class Metered(
        override val payload: DataChannelPayload,
        val receipt: DeliveryReceipt,
    ) : InboundDelivery

    /**
     * Nothing is charged for this one, because its charge was already returned where its buffer was.
     *
     * The producer is RFC 8831 §6.6's empty message: it rides one `0x00` marker byte that is stripped at
     * decode, and the buffer holding that byte is released there — so the window space it was holding is
     * returned there too, rather than being owed by a payload that no longer references anything.
     */
    class Unmetered(
        override val payload: DataChannelPayload,
    ) : InboundDelivery
}

/**
 * Give back the buffer **and** the receive-window space — the only way a message nobody consumes leaves.
 *
 * See [InboundDelivery] for why the two are one call. The payload is released first so that a credit which
 * races a teardown cannot leave the buffer behind.
 */
internal fun InboundDelivery.discard(stack: DataChannelMachine) {
    payload.release()
    creditTo(stack)
}

/**
 * Give back the receive-window space only — for a message the application **has** consumed, whose buffer
 * was transferred to it and is therefore not this stack's to release (see `DataChannelConnection.receive`).
 *
 * A separate name from [discard] rather than a Boolean, because a reader at either call site must not have
 * to check whether the other one also frees.
 */
internal fun InboundDelivery.consumed(stack: DataChannelMachine) {
    creditTo(stack)
}

private fun InboundDelivery.creditTo(stack: DataChannelMachine) {
    when (this) {
        is InboundDelivery.Metered -> stack.creditDelivery(receipt)
        is InboundDelivery.Unmetered -> Unit
    }
}

/**
 * Thrown to a caller awaiting [DataChannelMachine.open] / a channel `send` / `shutdown` when the stack
 * has torn down (transport closed, or the association aborted) — so the call fails fast with the typed
 * [reason] instead of suspending forever. [reason] is the association's [SctpFailureReason] when the
 * teardown was an abort, or null for a plain transport close.
 *
 * The typed [reason] is the discriminant, never the string. Re-parenting this onto socket's abstract
 * `SocketClosedException` (the QUIC-module extension point) — so a data-channel consumer catches it
 * uniformly with every other transport failure (ARCHITECTURE §3.1 "one thrown vocabulary") — is deferred with the
 * rest of the `SocketException` bridge: depending on `com.ditchoom:socket` collides socket's vendored
 * BoringSSL against buffer-crypto's on native (documented on the webrtc root's PeerConnectionFailureReason).
 */
public open class SctpClosedException(
    public val reason: SctpFailureReason?,
    cause: Throwable? = null,
) : Exception("SCTP data-channel stack closed${reason?.let { ": $it" } ?: ""}", cause)

/** What is known of a message whose [send][DataChannelConnection.send] did not succeed. */
public enum class MessageFate {
    /** Nothing of it left this side: it can be sent again without arriving twice. */
    NotSent,

    /** It was on its way when the association ended, and the peer had not confirmed all of it. It may have arrived. */
    NotAcknowledged,
}

/** A message could not be sent because the channel or its association is over or is shutting down. [fate] says what became of it. */
public class SendFailedException(
    public val fate: MessageFate,
    reason: SctpFailureReason?,
    cause: Throwable? = null,
) : SctpClosedException(reason, cause)

/**
 * One open data channel as a buffer-flow [Connection]<[ReadBuffer]> (RFC 8831). [send] posts one
 * user message to the association on this channel's stream with the channel's ordering + reliability;
 * [receive] is the inbound message flow. [id] is the SCTP stream identifier (RFC 8832 §6).
 *
 * **Backpressure is the suspension.** [send] returns as soon as the association accepts the message
 * while its send buffer is shallow, but once queued-but-unsent bytes pass
 * [SctpConfig.sendBufferHighWaterBytes] it suspends the caller until the peer has acknowledged enough
 * to drain back to [SctpConfig.sendBufferLowWaterBytes]. So the obvious producer loop —
 * `for (chunk in source) channel.send(chunk)` — is already flow-controlled, and a sender that outruns
 * the wire is throttled rather than buffered without bound.
 *
 * The suspension remains the whole contract for an ordinary producer loop. [bufferedAmount] and
 * [awaitBufferedAmountLow] are there for the callers suspension cannot serve — a producer that must decide
 * whether to produce at all this tick, and a multiplexer choosing which channel to feed — and neither
 * replaces it.
 *
 * [send] says what became of the message. It returns when the association has it, which then sees to its delivery, also through an
 * orderly shutdown. When this channel or the association is over or shutting down it throws [SendFailedException], whose
 * [fate][SendFailedException.fate] is [MessageFate.NotSent]; when the association ends while [send] waits for room,
 * [MessageFate.NotAcknowledged].
 */
public class DataChannelConnection internal constructor(
    internal val streamId: StreamId,
    public val config: DataChannelConfig,
    private val stack: DataChannelMachine,
) : BufferedDataChannel {
    private val inbound = Channel<InboundDelivery>(Channel.UNLIMITED)
    private var open = true
    private val _bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)

    override val stream: ChannelStream get() = ChannelStream.Open(streamId)

    /** The number of its stream; this channel always has one. */
    public val id: Long = streamId.value.toLong()

    override val bufferedAmount: StateFlow<BufferedAmount> get() = _bufferedAmount

    // Republished by the drive loop, which is the only place that may read the association. A projection,
    // never a counter this class keeps: see [BufferedDataChannel.bufferedAmount].
    internal fun publishBufferedAmount(bytes: Long) {
        _bufferedAmount.value = BufferedAmount(bytes)
    }

    override suspend fun send(message: DataChannelPayload) {
        if (!open) throw stack.notSent()
        stack.sendMessage(streamId, config, message)
    }

    /**
     * The inbound message flow. **Each buffer is transferred to the collector**, which owes it a
     * `freeIfNeeded()` once it has finished reading — it is a reassembly copy allocated from
     * `SctpConfig.bufferFactory`, and on a pooled or native-memory factory a collector that only reads it
     * keeps that memory out of circulation for the life of the process.
     *
     * Deliberately not drained on close: a closed channel's flow still emits what is already buffered in
     * it, so releasing those here would be taking messages the application can still legitimately read.
     * The corollary is that abandoning a channel with unread messages abandons their buffers too.
     *
     * **This is where receive-side flow control closes its loop.** The association's receive window keeps
     * a message's bytes charged until the upper layer is finished with it (RFC 4960 §3.3.2), and "finished"
     * is defined here as *the collector has had it* — the credit is posted after `emit`, never before. A
     * collector that takes its time therefore paces the peer through the a_rwnd on every SACK, which is the
     * only backpressure signal that reaches the far end at all; the `send()` suspension throttles the local
     * application and says nothing to the peer.
     *
     * The credit is in a `finally` because the terminal operators that end a flow do so **through** `emit`:
     * `first()` takes its value and then aborts the collection from inside the emit that delivered it, and
     * `take(n)` does the same on the nth. Crediting only on a normal return would therefore skip the credit
     * for exactly the two most common ways to read one message — the collector holds the payload, and the
     * window silently keeps the space. Posting it on the way out covers both, and posting it on a genuine
     * cancellation is harmless: at that point the flow is over, and whatever is still queued behind it is
     * dropped with the channel.
     */
    override fun receive(): Flow<DataChannelPayload> =
        flow {
            for (delivery in inbound) {
                try {
                    emit(delivery.payload)
                } finally {
                    delivery.consumed(stack)
                }
            }
        }

    /**
     * Close this data channel: stop delivering inbound messages, and reset the outgoing SCTP stream so
     * the peer's channel closes too (RFC 8831 §6.7 / RFC 6525). Returns as soon as the close is posted —
     * the reset itself is an exchange on the wire, and the stream id becomes reusable only once the peer
     * has reset its half in return. Idempotent: a second call posts nothing.
     */
    override suspend fun close() {
        closeLocal()
        stack.closeChannel(streamId)
    }

    internal fun deliver(delivery: InboundDelivery) {
        inbound.trySend(delivery)
    }

    internal fun closeLocal() {
        open = false
        inbound.close()
        // A closed channel has nothing left to drain — the association reclaims its unsent fragments at
        // teardown — so anyone waiting on `awaitBufferedAmountLow` is released rather than stranded on a
        // gauge that will never be republished again.
        _bufferedAmount.value = BufferedAmount.ZERO
    }
}

private val ORIGIN: Instant = Instant.fromEpochSeconds(0)

private fun Nanos.toInstant(): Instant = ORIGIN + raw.nanoseconds

private fun Instant.toNanos(): Nanos = Nanos((this - ORIGIN).inWholeNanoseconds)

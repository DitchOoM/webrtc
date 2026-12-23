@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalTime::class)

package com.ditchoom.webrtc.stun

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import kotlin.random.Random
import kotlin.time.ExperimentalTime

/** What happened to one Binding transaction of a [StunClientMachine]. */
@InternalStunApi
public sealed interface StunResult {
    /** The server [server] answered at [at]; [mapped] is the address it saw us at. */
    @InternalStunApi
    public class Done(
        public val server: PeerKey,
        public val mapped: TransportAddress?,
        public val at: Nanos,
    ) : StunResult

    /** No answer after Rc requests and the final Rm wait. */
    @InternalStunApi
    public class TimedOut(
        public val server: PeerKey,
        public val at: Nanos,
    ) : StunResult

    /** The network refused the request: [why]. */
    @InternalStunApi
    public class Refused(
        public val server: PeerKey,
        public val why: DatagramRefusal,
        public val at: Nanos,
    ) : StunResult
}

/**
 * Many STUN Binding transactions over one local end, as a [DatagramMachine]: the [StunTransaction] core (RFC 8489 section
 * 6.2.1 retransmission on the machine's clock) around socket's host. A reply counts only from the address the request went
 * to (RFC 8489 section 6.3.3 leaves that to the client).
 */
@InternalStunApi
public class StunClientMachine internal constructor(
    private val local: PeerKey,
    private val random: Random,
    private val policy: StunRetransmitPolicy = StunRetransmitPolicy(),
) : DatagramMachine {
    public constructor(local: PeerKey, policy: StunRetransmitPolicy = StunRetransmitPolicy()) : this(local, EntropyRandom(), policy)

    private class Live(
        val server: PeerKey,
        val tx: StunTransaction,
    ) {
        var started = false
    }

    private val live = LinkedHashMap<TransactionId, Live>()
    private val finished = ArrayList<StunResult>()

    private class Send(
        val of: Live,
        val request: ReadBuffer,
    )

    private val sends = ArrayDeque<Send>()

    /** Every result so far, oldest first. */
    public val results: List<StunResult> get() = finished

    /** When each request datagram was handed to the link, on the machine's clock, in nanoseconds. */
    public val sentAt: List<Long> get() = sentTimes
    private val sentTimes = ArrayList<Long>()

    /** Starts a Binding transaction towards [server] at the next flush. */
    public fun bindingRequest(server: PeerKey): TransactionId {
        val id = TransactionId.random(random)
        val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, id).encode()
        live[id] = Live(server, StunTransaction(id, request, policy))
        return id
    }

    private fun apply(
        l: Live,
        outs: List<StunTransactionOutput>,
        now: Nanos,
    ) {
        for (o in outs) {
            when (o) {
                is StunTransactionOutput.SendRequest -> sends.addLast(Send(l, o.datagram))
                is StunTransactionOutput.Completed -> {
                    // The message is a view over the lent datagram, so what is needed is read now.
                    val mapped = o.response.firstOrNull(StunAttributeType.XorMappedAddress)?.asXorMappedAddress(o.response.transactionId)
                    finished += StunResult.Done(l.server, mapped, now)
                    o.response.release()
                }
                is StunTransactionOutput.Failed -> finished += StunResult.TimedOut(l.server, now)
            }
        }
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ): Unit = Unit // a request may wait for its link, and goes out with the first flush

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val payload = d.payload
        val message = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
        val l = live[message.transactionId]
        if (l == null || from != l.server) {
            message.release()
            return
        }
        apply(l, l.tx.handle(StunTransactionEvent.ResponseReceived(message), now.toInstant()), now)
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ): Unit = Unit // the id that says which transaction it answered is gone with it: the request is sent again in its time

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        for (l in live.values) {
            if (l.server == peer && !l.tx.isTerminal) {
                l.tx.abandon()
                finished += StunResult.Refused(peer, why, now)
            }
        }
    }

    /**
     * Ends every transaction, and none is tried again: what is asked afterwards goes over the link that is hosted under this end then, and is
     * refused when there is none.
     */
    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (on != local) return
        while (sends.isNotEmpty()) sends.removeFirst().request.freeIfNeeded()
        for (l in live.values) {
            if (!l.tx.isTerminal) {
                l.tx.abandon()
                finished += StunResult.Refused(l.server, why, now)
            }
        }
        live.clear()
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val instant = now.toInstant()
        for (l in live.values) {
            if (l.tx.isTerminal) continue
            if (!l.started) {
                l.started = true
                apply(l, l.tx.handle(StunTransactionEvent.Start, instant), now)
            }
            val due = l.tx.nextDeadline()
            if (due != null && due.toNanos().raw <= now.raw) apply(l, l.tx.handle(StunTransactionEvent.TimerExpired, instant), now)
        }
        repeat(sends.size) {
            val s = sends.removeFirst()
            if (!s.of.tx.isTerminal && out.put(s.of.server, local, s.request) == Put.Full) {
                sends.addLast(s)
            } else {
                if (!s.of.tx.isTerminal) sentTimes += now.raw
                s.request.freeIfNeeded() // put copied it into the host's block
            }
        }
        live.values.removeAll { it.tx.isTerminal }
        var wake = if (sends.isEmpty()) DatagramWake.Idle else DatagramWake.at(now)
        for (l in live.values) l.tx.nextDeadline()?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
        return wake
    }
}

/** A STUN server answering Binding requests with the source address it saw (RFC 8489 section 6.3.1). */
@InternalStunApi
public class StunServerMachine(
    private val software: String? = null,
    private val integrityKey: (() -> ReadBuffer)? = null,
    private val withFingerprint: Boolean = false,
) : DatagramMachine {
    private class Reply(
        val to: PeerKey,
        val from: PeerKey,
        /** The end the link is hosted under, which [from] is an address of. */
        val link: PeerKey,
        val bytes: ReadBuffer,
    )

    private val replies = ArrayList<Reply>()

    /** How many Binding requests were answered. */
    public var served: Int = 0
        private set

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ): Unit = Unit // it speaks when it is spoken to

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val on = d.on
        val payload = d.payload
        val m = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
        try {
            if (m.messageType.stunClass != StunClass.Request || m.messageType.method != StunMethod.Binding) return
            val b = StunMessageBuilder.of(StunClass.SuccessResponse, StunMethod.Binding, m.transactionId)
            if (software != null) b.add(RawAttribute.ofText(StunAttributeType.Software, software))
            b.add(RawAttribute.ofXorMappedAddress(from.toTransportAddress(), m.transactionId))
            integrityKey?.let { b.addMessageIntegrity(it()) }
            if (withFingerprint) b.addFingerprint()
            // The reply leaves from the end the request arrived on (`on`), which matters for a wildcard-bound server.
            replies += Reply(from, on, d.wireOn, b.encode())
            served++
        } finally {
            m.release()
        }
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ): Unit = Unit // no Binding request is that large

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ): Unit = Unit

    /** What was to leave by it is dropped: its clients ask again. */
    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        val stranded = replies.filter { it.link == on }
        replies.removeAll(stranded)
        for (r in stranded) r.bytes.freeIfNeeded()
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val it = replies.iterator()
        while (it.hasNext()) {
            val r = it.next()
            if (out.put(r.to, r.from, r.bytes) != Put.Full) {
                r.bytes.freeIfNeeded()
                it.remove()
            } else {
                break
            }
        }
        return DatagramWake.Idle
    }
}

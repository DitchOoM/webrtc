@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.webrtc.linktrial

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.asXorMappedAddress
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.StunRetransmitPolicy
import com.ditchoom.webrtc.stun.StunTransaction
import com.ditchoom.webrtc.stun.StunTransactionEvent
import com.ditchoom.webrtc.stun.StunTransactionFailure
import com.ditchoom.webrtc.stun.StunTransactionOutput
import com.ditchoom.webrtc.stun.TransactionId
import kotlin.random.Random
import kotlin.time.Instant

// WANTED: StunTransaction(…, now: Nanos) -> Next. HAD TO WRITE: Instant <-> Nanos at every call, because the cores
// speak kotlin.time.Instant and the machine shape speaks Nanos.
private fun Nanos.toInstant(): Instant = Instant.fromEpochMilliseconds(0) + kotlin.time.Duration.parse("${raw}ns")
private fun Instant.toNanos(): Nanos = Nanos((this - Instant.fromEpochMilliseconds(0)).inWholeNanoseconds)

/** What happened to one transaction. */
sealed interface StunResult {
    data class Done(val server: PeerKey, val mapped: TransportAddress?, val at: Nanos) : StunResult
    data class TimedOut(val server: PeerKey, val at: Nanos) : StunResult
    data class Refused(val server: PeerKey, val why: DatagramRefusal, val at: Nanos) : StunResult
}

/** Many STUN client transactions over one link: the adapter around the UNCHANGED [StunTransaction] core. */
class StunClientMachine(
    private val local: PeerKey,
    private val random: Random,
    private val policy: StunRetransmitPolicy = StunRetransmitPolicy(),
) : DatagramMachine {
    private class Live(val server: PeerKey, val tx: StunTransaction, var started: Boolean = false)

    private val live = LinkedHashMap<TransactionId, Live>()
    val results = ArrayList<StunResult>()
    val sentAt = ArrayList<Long>()
    private val queue = ArrayList<Pair<PeerKey, ReadBuffer>>()

    fun bindingRequest(server: PeerKey): TransactionId {
        val id = TransactionId.random(random)
        val request = StunMessageBuilder.of(StunClass.Request, StunMethod.Binding, id).encode()
        live[id] = Live(server, StunTransaction(id, request, policy))
        return id
    }

    private fun apply(l: Live, outs: List<StunTransactionOutput>, now: Nanos) {
        for (o in outs) when (o) {
            is StunTransactionOutput.SendRequest -> queue += l.server to o.datagram
            is StunTransactionOutput.Completed -> {
                // The message is a view over the lent datagram: read what we need NOW (the slot is reused), release.
                results += StunResult.Done(l.server, o.response.firstOrNull(StunAttributeType.XorMappedAddress)?.asXorMappedAddress(o.response.transactionId), now)
                o.response.release()
            }
            is StunTransactionOutput.Failed -> results += StunResult.TimedOut(l.server, now)
        }
    }

    override fun onDatagram(from: PeerKey, on: PeerKey, payload: ReadBuffer, mark: EcnMark, now: Nanos) {
        val decoded = StunMessage.decode(payload) as? StunDecodeResult.Success ?: return
        val msg = decoded.message
        val l = live[msg.transactionId] ?: return
        // WANTED: the machine checks the response came from the address the request went to (RFC 8489 §6.3.3 leaves
        // that to the client). The link gives us `from` for free; the core takes only a message.
        if (from != l.server) return
        apply(l, l.tx.handle(StunTransactionEvent.ResponseReceived(msg), now.toInstant()), now)
    }

    override fun onPeerRefused(peer: PeerKey, refusal: DatagramRefusal, now: Nanos) {
        for ((id, l) in live.toList()) if (l.server == peer && !l.tx.isTerminal) {
            l.tx.abandon()
            results += StunResult.Refused(peer, refusal, now)
        }
    }

    override fun onFlush(out: DatagramOutlet, now: Nanos): Next {
        for ((_, l) in live) {
            if (l.tx.isTerminal) continue
            if (!l.started) { l.started = true; apply(l, l.tx.handle(StunTransactionEvent.Start, now.toInstant()), now) }
            val due = l.tx.nextDeadline()
            if (due != null && due.toNanos().raw <= now.raw) apply(l, l.tx.handle(StunTransactionEvent.TimerExpired, now.toInstant()), now)
        }
        queue.removeAll { (server, bytes) -> out.put(server, local, bytes).also { if (it) sentAt += now.raw } }
        live.entries.removeAll { it.value.tx.isTerminal }
        val earliest = live.values.mapNotNull { it.tx.nextDeadline() }.minOrNull() ?: return Next.Idle
        return Next.wakeAt(earliest.toNanos())
    }
}

/** A STUN server answering Binding requests with the source address it saw (RFC 8489 §6.3.1). */
class StunServerMachine(
    private val local: PeerKey,
    private val software: String? = null,
    private val integrityKey: (() -> ReadBuffer)? = null,
    private val withFingerprint: Boolean = false,
) : DatagramMachine {
    private val replies = ArrayList<Triple<PeerKey, PeerKey, ReadBuffer>>()
    var served = 0
        private set

    override fun onDatagram(from: PeerKey, on: PeerKey, payload: ReadBuffer, mark: EcnMark, now: Nanos) {
        val m = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
        if (m.messageType.stunClass != StunClass.Request || m.messageType.method != StunMethod.Binding) return
        val b = StunMessageBuilder.of(StunClass.SuccessResponse, StunMethod.Binding, m.transactionId)
        if (software != null) b.add(RawAttribute.ofText(StunAttributeType.Software, software))
        b.add(RawAttribute.ofXorMappedAddress(from.toTransportAddress(), m.transactionId))
        integrityKey?.let { b.addMessageIntegrity(it()) }
        if (withFingerprint) b.addFingerprint()
        replies += Triple(from, on, b.encode())
        served++
    }

    override fun onPeerRefused(peer: PeerKey, refusal: DatagramRefusal, now: Nanos) {}

    override fun onFlush(out: DatagramOutlet, now: Nanos): Next {
        // WANTED (and used): the reply leaves from the local address the request ARRIVED on (`on`), which matters for a
        // wildcard-bound server; SendRecords.source(i) carries it.
        replies.removeAll { (to, from, bytes) -> out.put(to, from, bytes) }
        return Next.Idle
    }
}

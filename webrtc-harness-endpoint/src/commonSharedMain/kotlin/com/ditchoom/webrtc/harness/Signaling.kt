package com.ditchoom.webrtc.harness

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.codec.encodeToPlatformBuffer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A signaling mailbox slot — the closed set of blobs the two peers exchange over the rendezvous relay.
 * An enum, not a bare string, so a `when` over it is exhaustive and a typo can't invent a dead slot.
 * [wire] is the on-relay key (namespaced by session inside [UdpSignaling.put]/[UdpSignaling.poll]).
 */
internal enum class Slot(
    val wire: String,
) {
    Offer("offer"),
    Answer("answer"),
    OffererCandidate("cand/offerer"),
    AnswererCandidate("cand/answerer"),

    /**
     * The one slot the ORCHESTRATOR writes rather than a peer: `run-interop.sh` publishes a record here
     * (over the mailbox's HTTP face) once it has moved the offerer onto the second carrier, and s8 waits
     * for it before restarting ICE. The mailbox is already reachable from both the harness and a running
     * peer, so this needs no new channel into the container — and it makes the switch an OBSERVED event
     * rather than a sleep either side would otherwise have to guess at (directive #4).
     */
    CarrierSwitch("carrier"),

    /**
     * The reverse-direction offer/answer pair (s10, issue #87). `Offer`/`Answer` above are offerer→answerer
     * and answerer→offerer *for rounds we originate*; a round the PEER originates cannot share them — the
     * record ids would collide with ours, and a peer writing into the slot we write is a second writer on a
     * slot the mailbox keys by (slot, id) alone. So a peer-originated round gets its own two slots, with its
     * own round numbering starting at 0.
     */
    PeerOffer("peer-offer"),
    PeerAnswer("peer-answer"),

    /**
     * The lifecycle word that asks the ANSWERER to restart ICE and re-offer (s10). Written by the offerer
     * once the harness has moved it onto the second carrier, and polled by every reflector family from the
     * loop it already polls the offer slot with — see `docs/DC_SEMANTICS_INTEROP_DESIGN.md` §4 for why the
     * reflector may act on a lifecycle word without ceasing to be dumb: it never learns *why* a fresh ICE
     * generation was asked for, and a lane that never writes this slot never reaches the code.
     */
    PeerRestart("peer-restart"),

    /** Our candidates of the generation that a [PeerOffer] of ours began: the peer reads them after that offer, and so knows whose they are. */
    RestartCandidate("cand/restart"),

    /** We write it when the data has moved to the generation of a [PeerOffer]: from then on the peer's messages go over the new pair. */
    Moved("moved"),
}

// [RecordId] — the per-slot record index wrapper — lives in commonMain (SignalingTypes.kt): `@JvmInline`
// value classes are only legal in common sources, not this per-target-compiled shared srcDir.

/**
 * The signaling between the two container peers: a UDP client of the rendezvous, a mailbox with keyed slots that both peers can reach.
 * A harness rendezvous and nothing more; the wire is [PutRequest], [GetRequest] and [MailboxResponse].
 *
 * Every request carries a nonce that its reply repeats. A reply that comes after its request was given up would otherwise be read as
 * the answer to the next one, and so on for ever. A PUT is sent again until its reply comes, and its [RecordId] makes that harmless.
 *
 * One instance is driven by one coroutine.
 */
internal class UdpSignaling internal constructor(
    private val socket: MailboxSocket,
    private val session: String,
    private val factory: BufferFactory,
) {
    private var nonceCounter: UInt = 0u

    private fun nextNonce(): UInt = nonceCounter++

    /** Puts [payload] as record [recordId] into [slot], again and again until the reply comes or [timeout] is over. */
    suspend fun put(
        slot: Slot,
        recordId: RecordId,
        payload: String,
        timeout: Duration = PUT_TIMEOUT,
    ): Boolean {
        val nonce = nextNonce()
        val request =
            PutRequestCodec.encodeToPlatformBuffer(PutRequest(OP_PUT, nonce, "$session/${slot.wire}", recordId.value.toUInt(), payload), factory)
        try {
            return withTimeoutOrNull(timeout) {
                while (true) {
                    // Paced here when nothing went out: the reply of a closed socket comes at once, and the loop would spin.
                    if (!socket.send(request)) {
                        delay(RETRANSMIT)
                    } else if (withTimeoutOrNull(RETRANSMIT) { replyTo(nonce) } != null) {
                        break
                    }
                }
                true
            } ?: false
        } finally {
            request.freeNativeMemory()
        }
    }

    /** The records of [slot] from index [since] on, in order. Empty when there are none yet or a datagram was lost: ask again. */
    suspend fun poll(
        slot: Slot,
        since: RecordId,
        timeout: Duration = GET_TIMEOUT,
    ): List<String> {
        val nonce = nextNonce()
        val request = GetRequestCodec.encodeToPlatformBuffer(GetRequest(OP_GET, nonce, "$session/${slot.wire}", since.value.toUInt()), factory)
        try {
            if (!socket.send(request)) return emptyList()
            return withTimeoutOrNull(timeout) { replyTo(nonce) }?.records?.map { it.payload } ?: emptyList()
        } finally {
            request.freeNativeMemory()
        }
    }

    fun close() = socket.close()

    private suspend fun replyTo(nonce: UInt): MailboxResponse? {
        while (true) {
            val response = socket.receive() ?: return null
            if (response.nonce == nonce) return response
        }
    }

    companion object {
        private val RETRANSMIT = 500.milliseconds
        private val PUT_TIMEOUT = 15.seconds
        private val GET_TIMEOUT = 1.seconds

        suspend fun open(
            host: String,
            port: Int,
            session: String,
            factory: BufferFactory,
        ): UdpSignaling = UdpSignaling(UdpMailboxSocket.open(host, port), session, factory)
    }
}

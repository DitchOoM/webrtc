package com.ditchoom.webrtc.linktrial

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.ArrivedHopLimit
import com.ditchoom.io.datagram.KernelArrival
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next

/**
 * WHAT I WISHED socket's sans-io module had (it has no datagram machine): the datagram sibling of `Machine`.
 * `Machine.onBytes(Inlet, Mark, now)` cannot carry an address, a local address or a per-datagram mark, and its rule 1
 * (unread bytes are offered again) is wrong for a datagram. `Next.Reoffer` and `Next.abort` are stream words too.
 */
interface DatagramMachine {
    /** One datagram, lent for this call only. [on] is the local end it arrived on (ICE has several sockets). */
    fun onDatagram(from: PeerKey, on: PeerKey, payload: ReadBuffer, mark: EcnMark, now: Nanos)

    /** A peer refused a record we sent (the link settled it Refused): the machine learns which one. */
    fun onPeerRefused(peer: PeerKey, refusal: DatagramRefusal, now: Nanos)

    /** Write what is owed. [Next.wakeAt] says when to call again; [Next.Idle] means only on input. */
    fun onFlush(out: DatagramOutlet, now: Nanos): Next
}

interface DatagramOutlet {
    /** False when there is no room: the machine keeps the datagram and the next flush offers it again. */
    fun put(to: PeerKey, from: PeerKey, payload: ReadBuffer, mark: EcnMark = EcnMark.NotEct): Boolean
}

/**
 * The loop body a driver runs for one link and one machine. HAD TO WRITE all of it: the fixed-stride record storage,
 * the settle bookkeeping, the lend of a slot as a ReadBuffer. A real datagram machine host would own this.
 */
class Pump(
    private val link: DatagramLink,
    private val machine: DatagramMachine,
    factory: BufferFactory,
    private val slots: Int = 16,
    private val stride: Int = 1500,
) {
    private val outbox = Outbox(factory, slots, stride)
    private val inbox = Inbox(factory, slots, stride)
    var refusedSeen = 0
        private set

    /** One pass: receive what waits, let the machine flush, send what is ready. Returns when to wake next. */
    fun turn(now: Nanos): Next {
        while (true) {
            val got =
                when (val r = link.receive(inbox)) {
                    is ReceiveResult.Got -> r.count
                    is ReceiveResult.Backlog -> r.count
                    ReceiveResult.Empty -> 0
                    is ReceiveResult.Refused -> 0
                }
            for (i in 0 until got) {
                machine.onDatagram(inbox.peer[i], inbox.on[i], inbox.view(i), inbox.mark[i], now)
            }
            if (got == 0) break
        }
        val next = machine.onFlush(outbox, now)
        drain(now)
        return next
    }

    private fun drain(now: Nanos) {
        while (outbox.pending > 0) {
            val before = outbox.pending
            val result = link.send(outbox)
            val took = (result as? SendResult.Took)?.count ?: return
            for (i in 0 until took) {
                val o = outbox.outcomes[i]
                if (o is RecordOutcome.Refused) {
                    refusedSeen++
                    machine.onPeerRefused(outbox.targets[outbox.head + i], o.reason, now)
                }
            }
            outbox.consume(took)
            if (took == 0 || outbox.pending == before) return
        }
    }
}

private class Outbox(factory: BufferFactory, val capacity: Int, val stride: Int) : SendRecords, DatagramOutlet {
    override val memory: PlatformBuffer = factory.allocate((capacity * stride).bytes)
    val targets = Array(capacity * 2) { PeerKey.Unknown }
    private val sources = Array(capacity * 2) { PeerKey.Unknown }
    private val lengths = IntArray(capacity * 2)
    private val marks = Array(capacity * 2) { EcnMark.NotEct }
    val outcomes = arrayOfNulls<RecordOutcome>(capacity * 2)
    var head = 0
    private var tail = 0
    val pending: Int get() = tail - head

    override val count: Int get() = pending
    override fun offset(index: Int) = ((head + index) % capacity) * stride
    override fun length(index: Int) = lengths[head + index]
    override fun segmentSize(index: Int) = lengths[head + index]
    override fun target(index: Int) = targets[head + index]
    override fun source(index: Int) = sources[head + index]
    override fun mark(index: Int) = marks[head + index]
    override fun settle(index: Int, outcome: RecordOutcome) {
        outcomes[index] = outcome
    }

    fun consume(n: Int) {
        head += n
        if (head == tail) { head = 0; tail = 0 }
    }

    override fun put(to: PeerKey, from: PeerKey, payload: ReadBuffer, mark: EcnMark): Boolean {
        if (pending == capacity) return false
        // one memcpy: SendRecords is "one block of memory", the cores hand out their own buffers.
        val len = payload.remaining()
        require(len <= stride) { "datagram of $len bytes over the record stride $stride" }
        memory.position(((tail) % capacity) * stride)
        memory.write(payload)
        memory.position(0)
        targets[tail] = to; sources[tail] = from; lengths[tail] = len; marks[tail] = mark
        tail++
        return true
    }
}

private class Inbox(factory: BufferFactory, override val capacity: Int, val stride: Int) : ReceiveRecords {
    override val memory: PlatformBuffer = factory.allocate((capacity * stride).bytes)
    val peer = Array(capacity) { PeerKey.Unknown }
    val on = Array(capacity) { PeerKey.Unknown }
    val mark = Array(capacity) { EcnMark.NotEct }
    private val offsets = IntArray(capacity)
    private val lengths = IntArray(capacity)

    override fun fill(
        index: Int, offset: Int, length: Int, peer: PeerKey, arrivedOn: PeerKey,
        mark: EcnMark, arrival: KernelArrival, hopLimit: ArrivedHopLimit,
    ) {
        offsets[index] = offset; lengths[index] = length
        this.peer[index] = peer; this.on[index] = arrivedOn; this.mark[index] = mark
    }

    /** HAD TO WRITE: a slot as a lent ReadBuffer. One slice object per datagram; ReceiveRecords offers no view. */
    fun view(index: Int): ReadBuffer {
        memory.setLimit(offsets[index] + lengths[index])
        memory.position(offsets[index])
        val v = memory.slice()
        memory.position(0)
        memory.setLimit(memory.capacity)
        return v
    }
}

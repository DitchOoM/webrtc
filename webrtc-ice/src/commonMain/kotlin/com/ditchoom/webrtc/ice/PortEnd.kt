@file:OptIn(ExperimentalAtomicApi::class, InternalLinkLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerAddress
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.endpoint
import com.ditchoom.sansio.LinkInfo
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Who sent a datagram, as the numbers of a [PeerKey]. */
internal class PeerBits {
    var family = PeerFamily.Unknown
        private set
    var port = 0
        private set
    var hi = 0L
        private set
    var lo = 0L
        private set

    /** The same as whoever reads the port was given it. */
    var address: SocketAddress = PortSlots.NO_ADDRESS
        private set

    fun set(peer: SocketAddress) {
        address = peer
        port = peer.port.number
        val v4 = v4Of(peer.ip)
        if (v4 != NOT_V4) {
            family = PeerFamily.V4
            hi = 0
            lo = v4
        } else {
            val ip = peer.ip as IpAddress.V6
            family = PeerFamily.V6
            hi = ip.hi
            lo = ip.lo
        }
    }

    fun isAt(key: PeerKey): Boolean = key.lo == lo && key.port == port && key.hi == hi && key.family == family
}

/** One session's end of a [SharedPortNetwork]. Its loop sends and receives, and the port's reader puts in what is for it. */
internal class PortEnd(
    private val port: SharedPortNetwork,
    private val session: SharedPortNetwork.PortSession,
    val local: PeerKey,
    private val way: SendWay,
    /** Wakes the session's loop. */
    val onNews: () -> Unit,
) : DatagramLink {
    private val arrived = PortQueue(port.room)
    private val peek = StunPeek()

    /** What was taken from [arrived] and not handed over yet: the loop had no room for more. */
    private var rest = PortSlot.NONE
    private var life = Life.Open

    private enum class Life { Open, Closed }

    override val info: LinkInfo get() = LinkInfo.Nothing
    override val capability: LinkCapability get() = CAPABILITY

    /** Nothing to wait on: [onNews] wakes the whole machine. */
    override val waits: LinkWaits get() = LinkWaits.Callbacks(LoopWake())

    private val limit =
        PayloadLimit.of(
            port.maxPayload.inWholeBytes
                .coerceIn(1, SharedPortNetwork.SLOT_BYTES.toLong())
                .toInt(),
        )

    override fun maxPayload(peer: PeerKey): PayloadLimit = limit

    /** The port's reader: [slot] is for this end. Whether it was taken; a closed end takes none. */
    fun offer(slot: PortSlot): Boolean =
        when (arrived.add(slot)) {
            PortQueue.Added.First -> {
                onNews()
                true
            }
            PortQueue.Added.Behind -> true
            PortQueue.Added.Over -> false
        }

    override fun receive(into: ReceiveRecords): ReceiveResult {
        if (life == Life.Closed) return CLOSED
        if (rest == PortSlot.NONE) rest = arrived.takeAll()
        var n = 0
        while (rest != PortSlot.NONE && n < into.capacity) {
            val slot = port.room[rest]
            rest = slot.next.load()
            val from = slot.peer
            heardFrom(from)
            if (slot.length > minOf(into.slotBytes, SharedPortNetwork.SLOT_BYTES)) {
                into.truncated(from.family, from.port, from.hi, from.lo, 0)
            } else {
                if (slot.memory.u8(0) > SharedPortNetwork.STUN_LAST_FIRST_BYTE) session.carries(from)
                val offset = n * into.slotBytes
                into.copy(slot, offset)
                into.fill(n, offset, slot.length)
                into.from(n, from.family, from.port, from.hi, from.lo, 0)
                n++
            }
            port.room.giveBack(slot)
            session.taken()
        }
        return when {
            n > 0 -> GOT[minOf(n, GOT.lastIndex)]
            port.isOver -> CLOSED
            else -> ReceiveResult.Empty
        }
    }

    /** The memory is the loop's, and its position and limit are left as they are. */
    private fun ReceiveRecords.copy(
        slot: PortSlot,
        offset: Int,
    ) {
        val position = memory.position()
        val limit = memory.limit()
        memory.setLimit(memory.capacity)
        memory.position(offset)
        memory.write(slot.memory)
        memory.position(position)
        memory.setLimit(limit)
    }

    override fun send(records: SendRecords): SendResult {
        if (life == Life.Closed || port.isOver) return REFUSED
        val memory = records.memory
        val position = memory.position()
        val limit = memory.limit()
        var n = 0
        while (n < records.count) {
            val at = records.offset(n)
            val length = records.length(n)
            memory.setLimit(memory.capacity)
            memory.position(at)
            memory.setLimit(at + length)
            // The answer comes to the port, and only this says whose it is.
            if (memory.u8(at) == 0 && peek.read(memory, at, length).isQuestion) session.asks(peek.idA, peek.idB)
            val outcome = port.send(addressOf(records.target(n)), memory, way)
            records.settle(n, outcome)
            if (outcome == RecordOutcome.WouldBlock) break
            n++
        }
        memory.setLimit(memory.capacity)
        memory.position(position)
        memory.setLimit(limit)
        return if (n < TOOK.size) TOOK[n] else SendResult.Took(n)
    }

    private val StunKind.isQuestion: Boolean get() = this == StunKind.Check || this == StunKind.Question

    private val keys = Array(KEPT) { PeerKey.Unknown }
    private val addresses = Array(KEPT) { PortSlots.NO_ADDRESS }
    private var nextKept = 0

    /**
     * The address [peer] was heard with is the one to send to from now on: a socket's own has in it what the system wants, and one that is written down
     * is made into that for each send.
     */
    private fun heardFrom(peer: PeerBits) {
        for (i in keys.indices) if (peer.isAt(keys[i])) addresses[i] = peer.address
    }

    /** The address of [peer], made once for each of the few there are, until it is heard. */
    private fun addressOf(peer: PeerKey): SocketAddress {
        for (i in keys.indices) if (keys[i] == peer) return addresses[i]
        val address = (peer.endpoint() as? PeerAddress.Endpoint)?.address ?: return PortSlots.NO_ADDRESS
        keys[nextKept] = peer
        addresses[nextKept] = address
        nextKept = (nextKept + 1) % KEPT
        return address
    }

    override fun forget(peer: PeerKey) = Unit

    override fun close(): LinkClosed {
        if (life == Life.Closed) return LinkClosed.Closed
        life = Life.Closed
        giveBack(rest)
        rest = PortSlot.NONE
        giveBack(arrived.end())
        session.closed(this)
        return LinkClosed.Closed
    }

    private fun giveBack(first: Int) {
        var at = first
        while (at != PortSlot.NONE) {
            val slot = port.room[at]
            at = slot.next.load()
            port.room.giveBack(slot)
            session.taken()
        }
    }

    private companion object {
        const val KEPT = 8
        const val BATCH = 16
        val CAPABILITY = LinkCapability(SendBatching.Multi(BATCH), ReceiveBatching.Multi(BATCH))
        val CLOSED = ReceiveResult.Refused(DatagramRefusal.LinkRefusal.Closed)
        val REFUSED = SendResult.Refused(DatagramRefusal.LinkRefusal.Closed)

        // One object for each count, made once.
        val GOT = Array(1025) { ReceiveResult.Got(it) }
        val TOOK = Array(1025) { SendResult.Took(it) }
    }
}

/**
 * The port takes one send at a time, and sessions on several threads and the reader send. Whoever finds it free sends at once, and before it lets go
 * also what the others have left meanwhile. Whoever finds it taken leaves its datagram and goes on. Nobody waits.
 */
internal class PortSender(
    private val channel: SharedPortChannel,
    private val slots: PortSlots,
) {
    private val left = PortQueue(slots)
    private val token = AtomicInt(FREE)

    fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        way: SendWay,
    ): DatagramSend {
        // What was left before goes first: it may be this sender's own.
        if (left.isEmpty && token.compareAndSet(FREE, TAKEN)) {
            try {
                return channel.send(to, payload, way)
            } finally {
                token.store(FREE)
                sendLeft()
            }
        }
        if (payload.remaining() > SharedPortNetwork.SLOT_BYTES) return DatagramSend.Dropped.TooBig
        val slot = slots.take()
        if (slot === slots.NONE_FREE) return DatagramSend.Dropped.Full
        slot.fill(payload)
        slot.to = to
        slot.way = way
        left.add(slot)
        sendLeft()
        return DatagramSend.Sent
    }

    /** Whoever holds the token looks again after it let go, so what was left while it was held is seen by one of the two. */
    private fun sendLeft() {
        while (!left.isEmpty && token.compareAndSet(FREE, TAKEN)) {
            try {
                var at = left.takeAll()
                while (at != PortSlot.NONE) {
                    val slot = slots[at]
                    at = slot.next.load()
                    channel.send(slot.to, slot.memory, slot.way) // one that finds no room is lost, as on the way
                    slot.to = PortSlots.NO_ADDRESS
                    slots.giveBack(slot)
                }
            } finally {
                token.store(FREE)
            }
        }
    }

    private companion object {
        const val FREE = 0
        const val TAKEN = 1
    }
}

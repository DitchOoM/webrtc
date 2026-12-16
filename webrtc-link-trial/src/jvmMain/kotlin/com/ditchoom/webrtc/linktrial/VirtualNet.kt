package com.ditchoom.webrtc.linktrial

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.ArrivedHopLimit
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.KernelArrival
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.Nanos

/**
 * A virtual UDP network of [VirtualLink]s on one manual clock. This IS the "virtual link" socket has only as a
 * test fake inside :quic-quiche coreTest (FakeDatagramLink); no engine implements DatagramLink anywhere.
 */
class VirtualNet(private val latencyNanos: Long = 0L) {
    var now: Nanos = Nanos(0)
    private val links = HashMap<PeerKey, VirtualLink>()
    private val inFlight = ArrayList<InFlight>()
    var dropRule: (from: PeerKey, to: PeerKey, index: Int) -> Boolean = { _, _, _ -> false }
    var sentCount = 0
        private set
    val log = ArrayList<String>()

    class InFlight(val at: Long, val from: PeerKey, val to: PeerKey, val onKey: PeerKey, val bytes: ByteArray)

    fun link(local: PeerKey, factory: BufferFactory): VirtualLink = VirtualLink(this, local, factory).also { links[local] = it }

    internal fun submit(from: PeerKey, source: PeerKey, to: PeerKey, bytes: ByteArray): RecordOutcome {
        val dst = links[to] ?: return RecordOutcome.Refused(DatagramRefusal.NoRoute.Host)
        val index = sentCount++
        log += "t=${now.raw} $from -> $to len=${bytes.size}"
        if (dropRule(from, to, index)) return RecordOutcome.Sent // the network took it and lost it
        inFlight += InFlight(now.raw + latencyNanos, from, to, to, bytes)
        return RecordOutcome.Sent
    }

    /** Moves the clock to [t] and delivers everything due. */
    fun advanceTo(t: Nanos) {
        now = t
        val due = inFlight.filter { it.at <= t.raw }
        inFlight.removeAll(due.toSet())
        for (d in due.sortedBy { it.at }) links[d.to]?.inbox?.addLast(d)
    }

    /** The earliest time something is in flight, or null. */
    fun nextDelivery(): Long? = inFlight.minOfOrNull { it.at }
}

class VirtualLink(private val net: VirtualNet, private val local: PeerKey, private val factory: BufferFactory) : DatagramLink {
    internal val inbox = ArrayDeque<VirtualNet.InFlight>()
    override val capability = LinkCapability(SendBatching.Multi(16), ReceiveBatching.Multi(16))
    override val waits: LinkWaits = LinkWaits.Callbacks
    var mtu = 1200

    override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(mtu)

    override fun send(records: SendRecords): SendResult {
        for (i in 0 until records.count) {
            val bytes = ByteArray(records.length(i))
            val m: PlatformBuffer = records.memory
            val off = records.offset(i)
            for (k in bytes.indices) bytes[k] = m.get(off + k)
            val src = records.source(i).let { if (it == PeerKey.Unknown) local else it }
            records.settle(i, net.submit(local, src, records.target(i), bytes))
        }
        return SendResult.Took(records.count)
    }

    override fun receive(into: ReceiveRecords): ReceiveResult {
        var n = 0
        while (n < into.capacity && inbox.isNotEmpty()) {
            val d = inbox.removeFirst()
            // ReceiveRecords does not say how big a slot is: derived from capacity (a defect, see the write-up).
            val off = n * (into.memory.capacity / into.capacity)
            for (k in d.bytes.indices) into.memory.set(off + k, d.bytes[k])
            into.fill(n, off, d.bytes.size, d.from, local, EcnMark.NotEct, KernelArrival.Absent, ArrivedHopLimit.Absent)
            n++
        }
        return if (n == 0) ReceiveResult.Empty else ReceiveResult.Got(n)
    }

    override fun forget(peer: PeerKey) {}

    override fun close(): LinkClosed = LinkClosed.Closed
}

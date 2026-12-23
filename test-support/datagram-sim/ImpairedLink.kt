@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.VirtualDatagramLink
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos

/** What the network does to one datagram it took. */
internal sealed interface Fate {
    /** What arrives of [bytes], in order: each with its delay in nanoseconds. */
    fun arrivals(bytes: ByteArray): List<Pair<Long, ByteArray>> =
        when (this) {
            Lost -> emptyList()
            is After -> listOf(nanos to bytes)
            is Twice -> listOf(first to bytes, second to bytes.copyOf())
            is Damaged -> {
                val damaged = 0L to bytes.copyOf().also(damage)
                when (intact) {
                    Intact.AfterTheCopy -> listOf(damaged, 0L to bytes)
                    Intact.BeforeTheCopy -> listOf(0L to bytes, damaged)
                    Intact.Never -> listOf(damaged)
                }
            }
        }

    /** It is lost. */
    data object Lost : Fate

    /** It arrives [nanos] after it was sent. Two datagrams with different delays may arrive in either order. */
    class After(
        val nanos: Long,
    ) : Fate

    /** It arrives twice, [first] and [second] nanoseconds after it was sent. */
    class Twice(
        val first: Long,
        val second: Long,
    ) : Fate

    /** It arrives damaged as [damage] says, and intact as [intact] says. */
    class Damaged(
        val intact: Intact,
        val damage: (ByteArray) -> Unit,
    ) : Fate

    /** Where the intact datagram arrives, seen from its damaged copy. */
    enum class Intact { AfterTheCopy, BeforeTheCopy, Never }
}

/** Decides each datagram's [Fate]; [index] counts every datagram this link took, from 0. */
internal fun interface Impairment {
    fun of(
        index: Int,
        from: PeerKey,
        to: PeerKey,
        bytes: Int,
    ): Fate

    companion object {
        val Clean: Impairment = Impairment { _, _, _, _ -> Fate.After(0) }
    }
}

/**
 * A [DatagramLink] in front of one of socket's [VirtualDatagramLink]s that adds what the virtual net does not do: delivery in
 * another order than sending, and duplicates. Each datagram the host sends is held until its [Fate] says, then handed to the
 * virtual link at that time on the net's clock, so the virtual net's own loss rule, latency and route changes still apply.
 *
 * The driver calls [release] before it turns the hosts and asks [nextRelease] for the next wake ([run] does both).
 */
internal class ImpairedLink(
    private val net: com.ditchoom.io.testkit.datagram.VirtualDatagramNet,
    val inner: VirtualDatagramLink,
    private val factory: BufferFactory,
    var impairment: Impairment = Impairment.Clean,
) : DatagramLink {
    private class Held(
        val due: Long,
        val order: Int,
        val to: PeerKey,
        val from: PeerKey,
        val bytes: ByteArray, // test code: a copy per held datagram is fine
    )

    private val held = ArrayList<Held>()
    private val outbox = DatagramOutbox(inner, factory, 64, 1500)
    private var taken = 0
    private var arrivalOrder = 0

    /** While true nothing held is released: the datagrams wait in order, and go out when this is cleared. */
    var paused: Boolean = false

    /** Sees a copy of every datagram the host hands to this link, before its fate; tests read the wire with it. */
    var tap: ((ByteArray) -> Unit)? = null

    /** Datagrams the host handed to this link. */
    val sent: Int get() = taken

    override val info: LinkInfo get() = inner.info
    override val capability: LinkCapability get() = inner.capability
    override val waits: LinkWaits get() = inner.waits
    override val pathEpoch: PathEpoch get() = inner.pathEpoch

    override fun maxPayload(peer: PeerKey): PayloadLimit = inner.maxPayload(peer)

    override fun send(records: SendRecords): SendResult {
        for (i in 0 until records.count) {
            val length = records.length(i)
            if (length > inner.mtu) {
                records.settle(i, RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.Over(inner.mtu.bytes)))
                continue
            }
            val to = records.target(i)
            val from = records.source(i).let { if (it.family == PeerFamily.Unknown) inner.local else it }
            val memory = records.memory
            val offset = records.offset(i)
            val savedPosition = memory.position()
            val savedLimit = memory.limit()
            memory.setLimit(memory.capacity)
            memory.position(offset)
            memory.setLimit(offset + length)
            val bytes = memory.readByteArray(length).copyOf() // on js the array is the lent memory itself
            memory.setLimit(memory.capacity)
            memory.setLimit(savedLimit)
            memory.position(savedPosition)
            tap?.invoke(bytes.copyOf())
            val index = taken++
            for ((delay, arriving) in impairment.of(index, from, to, length).arrivals(bytes)) hold(net.now.raw + delay, to, from, arriving)
            records.settle(i, RecordOutcome.Sent)
        }
        return SendResult.Took(records.count)
    }

    private fun hold(
        due: Long,
        to: PeerKey,
        from: PeerKey,
        bytes: ByteArray,
    ) {
        held += Held(due, arrivalOrder++, to, from, bytes)
    }

    /** Hands every held datagram that is due at [now] to the virtual link, in due order. */
    fun release(now: Nanos) {
        if (held.isEmpty() || paused) return
        val due = held.filter { it.due <= now.raw }.sortedWith(compareBy({ it.due }, { it.order }))
        if (due.isEmpty()) return
        held.removeAll(due.toSet())
        for (h in due) {
            val view = factory.wrap(h.bytes)
            outbox.put(h.to, h.from, view)
            val took = (inner.send(outbox) as? SendResult.Took)?.count ?: 0
            outbox.consume(took)
        }
    }

    /** When the earliest held datagram is due. */
    fun nextRelease(): DatagramWake =
        if (paused) {
            DatagramWake.Idle
        } else {
            held.minOfOrNull { it.due }?.let { DatagramWake.at(Nanos(it)) }
                ?: DatagramWake.Idle
        }

    override fun receive(into: ReceiveRecords): ReceiveResult = inner.receive(into)

    override fun forget(peer: PeerKey) = inner.forget(peer)

    /** What is still held is lost, as on a socket that is closed, and its memory is given back. */
    override fun close(): LinkClosed {
        held.clear()
        outbox.free()
        return inner.close()
    }
}

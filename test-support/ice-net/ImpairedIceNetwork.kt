@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.stun.TransportAddress

/**
 * An [IceNetwork] whose ends delay, lose and duplicate what they send, as [impairment] places it ([Fate] of datagram number
 * `index`, counted over every end this network opened). A datagram is held until its time, then handed to the end underneath at
 * that instant of the underlying clock, so the net's own latency, loss rule and routing still apply, and a delay that differs from
 * one datagram to the next reorders them. The loop is woken for the next release: nothing sleeps, nothing is drawn.
 */
internal class ImpairedIceNetwork(
    private val under: IceNetwork,
    private val factory: BufferFactory,
    var impairment: Impairment,
) : IceNetwork {
    private var taken = 0

    /** Datagrams handed to an end of this network. */
    val sent: Int get() = taken

    /** Datagrams the impairment lost. */
    var lost: Int = 0
        private set

    /** Sees each datagram as it leaves its end at a time in nanoseconds, before its fate; one it answers false for is lost. */
    var passes: (end: TransportAddress, to: PeerKey, bytes: ByteArray, at: Long) -> Boolean = { _, _, _, _ -> true }

    /** Datagrams the impairment delivered twice. */
    var duplicated: Int = 0
        private set

    override fun enter(): LoopNetwork = under.enter().wrapping { ImpairedLoop(it) }

    private class Held(
        val due: Long,
        val order: Int,
        val to: PeerKey,
        val from: PeerKey,
        val bytes: ByteArray, // test code: one copy per held datagram
    )

    private inner class ImpairedLoop(
        private val inner: ParkedLoop,
    ) : ParkedLoop by inner {
        private val links = ArrayList<ImpairedEnd>()

        override fun now(): Nanos {
            val now = inner.now()
            for (link in links) link.release(now)
            return now
        }

        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened =
            when (val opened = inner.open(at, fragmentation)) {
                is EndOpened.Opened -> EndOpened.Opened(opened.local, ImpairedEnd(opened.local, opened.link).also { links += it })
                is EndOpened.Refused -> opened
            }

        override suspend fun park(until: DatagramWake) {
            var wake = until
            for (link in links) wake = wake.earlier(link.nextRelease())
            inner.park(wake)
        }

        override fun close() {
            inner.close()
        }
    }

    private inner class ImpairedEnd(
        private val local: TransportAddress,
        private val link: DatagramLink,
    ) : DatagramLink by link {
        private val held = ArrayList<Held>()
        private val outbox = DatagramOutbox(link, factory, 16, 1500)
        private var arrivalOrder = 0

        // The clock of the loop that sends: the last instant [release] saw, which is the instant of the turn that is sending.
        private var lastNow = 0L

        override fun send(records: SendRecords): SendResult {
            val now = lastNow
            for (i in 0 until records.count) {
                val length = records.length(i)
                val to = records.target(i)
                val from = records.source(i)
                val memory = records.memory
                memory.setLimit(memory.capacity)
                memory.position(records.offset(i))
                memory.setLimit(records.offset(i) + length)
                val bytes = memory.readByteArray(length).copyOf() // on js the array is the lent memory itself
                memory.setLimit(memory.capacity)
                val index = taken++
                val fate = if (passes(local, to, bytes, now)) impairment.of(index, from, to, length) else Fate.Lost
                if (fate == Fate.Lost) lost++
                if (fate is Fate.Twice) duplicated++
                for ((delay, arriving) in fate.arrivals(bytes)) held += Held(now + delay, arrivalOrder++, to, from, arriving)
                records.settle(i, RecordOutcome.Sent)
            }
            return SendResult.Took(records.count)
        }

        fun release(now: Nanos) {
            lastNow = now.raw
            if (held.isEmpty()) return
            val due = held.filter { it.due <= now.raw }.sortedWith(compareBy({ it.due }, { it.order }))
            if (due.isEmpty()) return
            held.removeAll(due.toSet())
            for (h in due) {
                outbox.put(h.to, h.from, factory.wrap(h.bytes))
                val took = (link.send(outbox) as? SendResult.Took)?.count ?: 0
                outbox.consume(took)
            }
        }

        fun nextRelease(): DatagramWake = held.minOfOrNull { it.due }?.let { DatagramWake.at(Nanos(it)) } ?: DatagramWake.Idle

        override fun close(): LinkClosed {
            held.clear()
            return link.close()
        }
    }
}

/**
 * A schedule of fates with no draw: datagram number `index` is lost when the running count of [loss] crosses a whole number there,
 * duplicated the same way for [duplicate], and delayed by [minDelayNanos] plus a share of the span up to [maxDelayNanos] taken from the
 * golden-ratio sequence of its index (a fixed spread, so neighbours differ and arrive out of order). The same schedule gives the same
 * trace on every run and platform.
 */
internal class PlacedImpairment(
    private val loss: Double = 0.0,
    private val duplicate: Double = 0.0,
    private val minDelayNanos: Long = 0,
    private val maxDelayNanos: Long = 0,
    /** Loss and duplication place only the first [lossEndsAfter] datagrams; later ones are only delayed. A pattern needs an end. */
    private val lossEndsAfter: Int = Int.MAX_VALUE,
) : Impairment {
    init {
        require(loss in 0.0..1.0 && duplicate in 0.0..1.0) { "loss and duplicate are fractions" }
        require(minDelayNanos <= maxDelayNanos) { "min delay is not above max delay" }
    }

    private fun delay(phase: Double): Long {
        val share = phase - kotlin.math.floor(phase)
        return minDelayNanos + ((maxDelayNanos - minDelayNanos) * share).toLong()
    }

    override fun of(
        index: Int,
        from: PeerKey,
        to: PeerKey,
        bytes: Int,
    ): Fate =
        when {
            index < lossEndsAfter && crosses(loss, index.toDouble()) -> Fate.Lost
            index < lossEndsAfter && crosses(duplicate, index + HALF_STEP) -> Fate.Twice(delay(index * GOLDEN), delay((index + 1) * GOLDEN))
            else -> Fate.After(delay(index * GOLDEN))
        }

    private fun crosses(
        fraction: Double,
        index: Double,
    ): Boolean = fraction > 0.0 && kotlin.math.floor((index + 1) * fraction) > kotlin.math.floor(index * fraction)

    private companion object {
        const val GOLDEN = 0.6180339887498949
        const val HALF_STEP = 0.5
    }
}

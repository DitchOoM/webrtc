@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch

/** Room for one datagram that waits: for the loop of its session, or for the socket. It is in one list at a time, or with whoever took it. */
internal class PortSlot(
    val index: Int,
    val memory: PlatformBuffer,
) {
    /** The slot after this one in the list it is in. */
    val next = AtomicInt(NONE)

    /** Of the datagram, which is larger than [memory] when only its sender is kept. */
    var length = 0
    val peer = PeerBits()

    var to: SocketAddress = PortSlots.NO_ADDRESS
    var way: SendWay = SendWay.Default

    fun fill(datagram: ReadBuffer) {
        length = datagram.remaining()
        memory.resetForWrite()
        if (length <= memory.capacity) {
            val at = datagram.position()
            memory.write(datagram)
            datagram.position(at)
        }
        memory.resetForRead()
    }

    companion object {
        const val NONE = -1
    }
}

/**
 * The slots of one shared port: all its sessions take from the same ones, so a session that waits holds none. A slot is made when all others are
 * taken, up to [most], and stays. Any thread may take one and give one back; nobody waits and nothing is made for it.
 */
internal class PortSlots(
    private val factory: BufferFactory,
    private val most: Int,
    private val slotBytes: Int,
) {
    private val nothing = PortSlot(PortSlot.NONE, factory.allocate(1.bytes))
    private val slots = AtomicArray(Array(most) { nothing })
    private val made = AtomicInt(0)
    private val out = AtomicInt(0)

    /** The first spare slot in the lower half, and above it a number that every change moves on, so that a change under way sees every other one. */
    private val spare = AtomicLong(pack(0, PortSlot.NONE))

    operator fun get(index: Int): PortSlot = slots.loadAt(index)

    /** How many more may be taken, exact when nobody takes or gives back meanwhile. */
    val left: Int get() = most - out.load()

    /** A slot, or [NONE_FREE]. */
    fun take(): PortSlot {
        val slot = spareOrNew()
        if (slot !== nothing) out.incrementAndFetch()
        return slot
    }

    private fun spareOrNew(): PortSlot {
        while (true) {
            val head = spare.load()
            val first = head.toInt()
            if (first == PortSlot.NONE) return make()
            val slot = slots.loadAt(first)
            if (spare.compareAndSet(head, pack(head + ONE_CHANGE, slot.next.load()))) return slot
        }
    }

    private fun make(): PortSlot {
        while (true) {
            val index = made.load()
            if (index == most) return NONE_FREE
            if (!made.compareAndSet(index, index + 1)) continue
            val slot = PortSlot(index, factory.allocate(slotBytes.bytes))
            slots.storeAt(index, slot)
            return slot
        }
    }

    fun giveBack(slot: PortSlot) {
        while (true) {
            val head = spare.load()
            slot.next.store(head.toInt())
            if (spare.compareAndSet(head, pack(head + ONE_CHANGE, slot.index))) break
        }
        out.decrementAndFetch()
    }

    /** How many slots there are, spare or not. */
    val count: Int get() = made.load()

    /** How many are spare. For a test, when nothing moves. */
    val spareCount: Int
        get() {
            var n = 0
            var at = spare.load().toInt()
            while (at != PortSlot.NONE) {
                n++
                at = slots.loadAt(at).next.load()
            }
            return n
        }

    /** Nobody uses a slot any more. */
    fun free() {
        for (index in 0 until made.load()) slots.loadAt(index).memory.freeIfNeeded()
        nothing.memory.freeIfNeeded()
    }

    /** What [take] answers when every slot is taken. */
    val NONE_FREE: PortSlot get() = nothing

    companion object {
        val NO_ADDRESS: SocketAddress =
            SocketAddress(
                com.ditchoom.address.IpAddress
                    .V4(0),
                com.ditchoom.address.Port(1),
            )
        private const val ONE_CHANGE = 1L shl Int.SIZE_BITS

        private fun pack(
            changes: Long,
            first: Int,
        ): Long = (changes and (ONE_CHANGE - 1).inv()) or (first.toLong() and (ONE_CHANGE - 1))
    }
}

/**
 * Slots on their way from any number of threads to one. What is taken at a time is handed over in the order it came. It is a stack that its reader
 * takes whole and turns round.
 */
internal class PortQueue(
    private val slots: PortSlots,
) {
    private val last = AtomicInt(PortSlot.NONE)

    val isEmpty: Boolean get() = last.load() < 0

    /** What became of a slot that was to be added. */
    enum class Added { First, Behind, Over }

    fun add(slot: PortSlot): Added {
        while (true) {
            val before = last.load()
            if (before == OVER) return Added.Over
            slot.next.store(before)
            if (last.compareAndSet(before, slot.index)) return if (before == PortSlot.NONE) Added.First else Added.Behind
        }
    }

    /** Takes all there is and answers the index of the oldest, from which [PortSlot.next] leads to the others, or [PortSlot.NONE]. */
    fun takeAll(): Int = turned(last.exchange(PortSlot.NONE))

    /** The same, and nothing is added from now on. */
    fun end(): Int = turned(last.exchange(OVER))

    private fun turned(newest: Int): Int {
        var before = PortSlot.NONE
        var at = newest
        while (at >= 0) {
            val slot = slots[at]
            val older = slot.next.load()
            slot.next.store(before)
            before = at
            at = older
        }
        return before
    }

    private companion object {
        const val OVER = -2
    }
}

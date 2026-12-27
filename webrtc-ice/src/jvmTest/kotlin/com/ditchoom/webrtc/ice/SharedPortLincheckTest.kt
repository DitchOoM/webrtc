@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test

/** The lock-free parts of a shared port, in every order of their steps. */
class SharedPortLincheckTest {
    private fun options() = ModelCheckingOptions().threads(3).actorsPerThread(3).actorsBefore(1).actorsAfter(2).iterations(30).invocationsPerIteration(2_000)

    /** No slot is with two at a time, and none is lost. */
    class Slots {
        private val slots = PortSlots(BufferFactory.Default, most = 2, slotBytes = 1)
        private val held = AtomicIntegerArray(2)

        /** Takes one, has it alone, and gives it back; or there is none. */
        @Operation
        fun use(): Boolean {
            val slot = slots.take()
            if (slot === slots.NONE_FREE) return false
            check(held.incrementAndGet(slot.index) == 1) { "slot ${slot.index} is with two" }
            held.decrementAndGet(slot.index)
            slots.giveBack(slot)
            return true
        }

        @Validate
        fun allAreBack() = check(slots.spareCount == slots.count) { "${slots.spareCount} of ${slots.count}" }
    }

    @Test
    fun aSlotIsWithOneAtATime() {
        // As many threads as slots: there is always one, which is what the calls answer in any order.
        options().threads(2).check(Slots::class.java)
    }

    /** What two add, one takes in the order of each, and nothing is added after the end. */
    class Queue {
        private val slots = PortSlots(BufferFactory.Default, most = 32, slotBytes = 1)
        private val queue = PortQueue(slots)
        private var over = false

        @Operation
        fun add(
            @Param(gen = IntGen::class, conf = "1:9") number: Int,
        ): Boolean {
            val slot = slots.take()
            slot.length = number
            if (queue.add(slot) != PortQueue.Added.Over) return true
            slots.giveBack(slot)
            return false
        }

        private fun read(first: Int): List<Int> {
            val got = ArrayList<Int>()
            var at = first
            while (at != PortSlot.NONE) {
                val slot = slots[at]
                got += slot.length
                at = slot.next.load()
                slots.giveBack(slot)
            }
            return got
        }

        @Operation(nonParallelGroup = "reader")
        fun takeAll(): List<Int> = if (over) emptyList() else read(queue.takeAll())

        @Operation(nonParallelGroup = "reader")
        fun end(): List<Int> {
            if (over) return emptyList()
            over = true
            return read(queue.end())
        }
    }

    @Test
    fun whatIsQueuedIsTakenOnceAndInOrder() = options().check(Queue::class.java)

    /** A key names one at a time, also when several share a bucket. */
    class Table {
        private val table = RouteTable("nobody", bucketBits = 1)

        @Operation
        fun set(
            @Param(gen = IntGen::class, conf = "1:2") key: Int,
            @Param(gen = IntGen::class, conf = "1:2") to: Int,
        ) = table.set(0, 0, key.toLong(), NAMES[to])

        @Operation
        fun setIfFree(
            @Param(gen = IntGen::class, conf = "1:2") key: Int,
            @Param(gen = IntGen::class, conf = "1:2") to: Int,
        ): Boolean = table.setIfFree(0, 0, key.toLong(), NAMES[to])

        @Operation
        fun remove(
            @Param(gen = IntGen::class, conf = "1:2") key: Int,
            @Param(gen = IntGen::class, conf = "1:2") from: Int,
        ) = table.remove(0, 0, key.toLong(), NAMES[from])

        @Operation
        fun find(
            @Param(gen = IntGen::class, conf = "1:2") key: Int,
        ): String = table.find(0, 0, key.toLong())

        private companion object {
            val NAMES = listOf("nobody", "one", "two")
        }
    }

    @Test
    fun aKeyNamesOneAtATime() = options().check(Table::class.java)
}

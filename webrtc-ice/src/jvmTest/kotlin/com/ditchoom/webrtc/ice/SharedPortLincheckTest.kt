@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.ReceivedDatagram
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.random.Random
import kotlin.test.Test

/** The lock-free parts of a shared port, in every order of their steps. */
class SharedPortLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .threads(3)
            .actorsPerThread(3)
            .actorsBefore(1)
            .actorsAfter(2)
            .iterations(30)
            .invocationsPerIteration(2_000)

    /** No slot is with two at a time, and none is lost. */
    class Slots {
        private val slots = PortSlots(BufferFactory.Default, most = 4, slotBytes = 1)
        private val held = AtomicIntegerArray(4)

        private fun take(): PortSlot =
            slots.take().also {
                check(it !== slots.NONE_FREE) { "there are as many as can be taken" }
                check(held.incrementAndGet(it.index) == 1) { "slot ${it.index} is with two" }
            }

        private fun giveBack(slot: PortSlot) {
            held.decrementAndGet(slot.index)
            slots.giveBack(slot)
        }

        @Operation
        fun one() = giveBack(take())

        /** The first is spare again while its old follower is still held: whoever was about to take the first must notice. */
        @Operation
        fun two() {
            val first = take()
            val second = take()
            giveBack(first)
            giveBack(second)
        }

        @Validate
        fun allAreBack() = check(slots.spareCount == slots.count) { "${slots.spareCount} of ${slots.count}" }
    }

    @Test
    fun aSlotIsWithOneAtATime() = options().threads(2).check(Slots::class.java)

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

    /** What it is to do, said without it: left to itself Lincheck compares with the queue on one thread, whose order may be wrong as well. */
    class QueueAsAList {
        private var waiting = ArrayList<Int>()
        private var over = false

        fun add(number: Int): Boolean = !over && waiting.add(number)

        fun takeAll(): List<Int> = waiting.also { waiting = ArrayList() }

        fun end(): List<Int> = takeAll().also { over = true }
    }

    @Test
    fun whatIsQueuedIsTakenOnceAndInOrder() = options().sequentialSpecification(QueueAsAList::class.java).check(Queue::class.java)

    /** The port takes one send at a time, and whoever finds it taken leaves its own to the one that has it: none is forgotten. */
    class Sender {
        private val taking = AtomicInteger()
        private val went = AtomicInteger()
        private val accepted = AtomicInteger()
        private val slots = PortSlots(BufferFactory.Default, most = 8, slotBytes = 1)
        private val sender =
            PortSender(
                object : SharedPortChannel {
                    override val local = HERE
                    override val maxPayload = 1.bytes

                    override suspend fun receiveEach(each: (ReceivedDatagram) -> Unit) = Unit

                    override fun send(
                        to: SocketAddress,
                        payload: ReadBuffer,
                        way: SendWay,
                    ): DatagramSend {
                        check(taking.incrementAndGet() == 1) { "two sends at once" }
                        went.incrementAndGet()
                        taking.decrementAndGet()
                        return DatagramSend.Sent
                    }

                    override fun way(
                        from: IpAddress,
                        fragmentation: EndFragmentation,
                    ) = SendWay.Default

                    override fun detach() = Unit
                },
                slots,
            )
        private val payload = BufferFactory.Default.allocate(1.bytes)

        @Operation
        fun send(): Boolean {
            if (sender.send(HERE, payload, SendWay.Default) != DatagramSend.Sent) return false
            accepted.incrementAndGet()
            return true
        }

        @Validate
        fun allWent() {
            check(went.get() == accepted.get()) { "${went.get()} of ${accepted.get()} went" }
            check(slots.spareCount == slots.count) { "${slots.spareCount} of ${slots.count} slots are back" }
        }

        private companion object {
            val HERE = SocketAddress(IpAddress("127.0.0.1"), Port(1))
        }
    }

    @Test
    fun aSendThatFindsThePortTakenIsNotForgotten() =
        options().actorsAfter(0).check(Sender::class.java) // a later send would take along what was forgotten

    /** A key names one at a time, also when several share a bucket. */
    class Table {
        private val table = RouteTable("nobody", Random(1), bucketBits = 1)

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

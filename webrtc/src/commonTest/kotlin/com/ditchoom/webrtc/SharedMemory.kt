@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The memory of sessions over real sockets, which use it on threads of their own. It is to be all back when their closes have returned. The network
 * gets another one: its threads end after that, and nothing waits for them.
 */
internal class SharedMemory : BufferFactory {
    private class Counting(
        private val from: BufferFactory,
    ) : BufferFactory by from {
        val made = AtomicInt(0)

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = from.allocate(size, byteOrder).also { made.fetchAndIncrement() }
    }

    private val chunks = Counting(BufferFactory.deterministic())
    private val pool = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 4096, defaultBufferSize = 8192.bytes, factory = chunks)

    override val allocatesNativeMemory: Boolean get() = true

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = pool.allocate(size, byteOrder)

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = pool.wrap(array, byteOrder)

    /** The reader of a shared port gives its memory back after the close that ends it has returned. */
    suspend fun awaitAllBack() {
        val inTime =
            withTimeoutOrNull(10.seconds) {
                while (chunks.made.load() != pool.stats().currentPoolSize) delay(1.milliseconds)
                true
            }
        assertTrue(inTime == true, "${chunks.made.load() - pool.stats().currentPoolSize} pieces did not come back within 10 seconds")
    }

    fun assertAllBack() {
        val made = chunks.made.load()
        assertTrue(made > 0, "nobody used it")
        assertEquals(0, made - pool.stats().currentPoolSize, "pieces of $made that did not come back")
        pool.trim(0.bytes)
    }
}

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What goes wrong inside the engine is a typed state for the scope that drives it. */
class EngineFailureTest {
    private val now = Instant.fromEpochSeconds(0)

    /** Hands out buffers until [remaining] is used up, then fails like an exhausted allocator. */
    private class FailingFactory(
        private val delegate: BufferFactory = BufferFactory.managed(),
    ) : BufferFactory {
        var remaining = Int.MAX_VALUE

        override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            check(remaining-- > 0) { "allocator exhausted" }
            return delegate.allocate(size, byteOrder)
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = delegate.wrap(array, byteOrder)
    }

    @Test
    fun a_failure_at_any_allocation_of_the_handshake_is_a_typed_terminal_state() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            var budget = 0
            while (!handshakeWith(budget, dtls13)) budget++
            assertTrue(budget > 50, "the failure hit $budget different places")
        }
    }

    /** True when the server finished its handshake within [budget] allocations; otherwise it failed typed. */
    private fun handshakeWith(
        budget: Int,
        dtls13: Boolean,
    ): Boolean {
        val factory = FailingFactory()
        val client = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), enableDtls13 = dtls13, random = Random(1)))
        val server = DtlsEngine(DtlsConfig(bufferFactory = factory, enableDtls13 = dtls13, random = Random(2)))
        factory.remaining = budget
        try {
            var state = server.start(DtlsRole.Server, now).state
            var toServer = client.start(DtlsRole.Client, now).records
            while (toServer.isNotEmpty()) {
                val toClient = mutableListOf<ReadBuffer>()
                for (datagram in toServer) {
                    val step = server.onDatagram(datagram, now)
                    state = step.state
                    toClient += step.records
                }
                toServer = toClient.flatMap { client.onDatagram(it, now).records }
            }
            if (state is DtlsState.Established) return true
            assertIs<DtlsState.Failed>(state, "budget $budget")
            assertEquals(null, server.nextDeadline(now))
            return false
        } finally {
            client.close()
            server.close()
        }
    }
}

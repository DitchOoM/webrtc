@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What a connection keeps of its handshake, and that this is enough for whatever of it comes late. */
class AfterTheHandshakeTest {
    private val start = Instant.fromEpochSeconds(0)

    /** The memory an engine has at the moment, by what it asked for. */
    private class Held : BufferFactory {
        private val pool = LeakTrackingFactory()
        private val out = ArrayList<Pair<PlatformBuffer, Long>>()

        override val allocatesNativeMemory: Boolean get() = pool.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = pool.allocate(size, byteOrder).also { out += it to size.inWholeBytes }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = pool.wrap(array, byteOrder)

        val bytes: Long get() = out.sumOf { (buffer, size) -> if (buffer.isFreed()) 0 else size }

        private fun PlatformBuffer.isFreed(): Boolean =
            try {
                slice().freeIfNeeded()
                false
            } catch (_: IllegalStateException) {
                true
            }

        fun assertAllBack() = pool.assertPoolDrained("a handshake and what came after it")
    }

    private class End(
        dtls13: Boolean,
    ) {
        val memory = Held()
        val engine = DtlsEngine(DtlsConfig(bufferFactory = memory, enableDtls13 = dtls13))
        val certificate = memory.bytes

        /** What the other one said, oldest first. */
        val heard = ArrayList<ReadBuffer>()
        val read = ArrayList<Int>()
        var state: DtlsState = DtlsState.Handshaking

        fun hear(
            record: ReadBuffer,
            now: Instant,
        ): DtlsStep {
            val step = engine.onDatagram(record, now)
            state = step.state
            for (data in step.applicationData) {
                read += data.readByte().toInt()
                data.freeIfNeeded()
            }
            return step
        }
    }

    private class Both(
        dtls13: Boolean,
        private val now: Instant,
    ) {
        val client = End(dtls13)
        val server = End(dtls13)

        init {
            server.engine.start(DtlsRole.Server, now)
            ship(client, client.engine.start(DtlsRole.Client, now))
            assertIs<DtlsState.Established>(client.state)
            assertIs<DtlsState.Established>(server.state)
        }

        fun ship(
            from: End,
            step: DtlsStep,
        ) {
            val to = if (from === client) server else client
            for (record in step.records) {
                to.heard += copied(record)
                ship(to, to.hear(record, now))
                record.freeIfNeeded()
            }
        }

        fun assertDataFlows() {
            for ((from, to) in listOf(client to server, server to client)) {
                val text = BufferFactory.Default.allocate(1.bytes)
                text.writeByte(42)
                text.resetForRead()
                to.read.clear()
                ship(from, from.engine.send(text, now))
                assertEquals(listOf(42), to.read)
            }
        }

        private fun copied(record: ReadBuffer): ReadBuffer {
            val copy = BufferFactory.Default.allocate(record.remaining().bytes)
            val at = record.position()
            copy.write(record)
            record.position(at)
            copy.resetForRead()
            return copy
        }

        fun close() {
            for (end in listOf(client, server)) {
                end.engine.close()
                end.memory.assertAllBack()
            }
        }
    }

    @Test
    fun littleIsKept() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            val both = Both(dtls13, start)
            for ((name, end) in listOf("client" to both.client, "server" to both.server)) {
                val kept = end.memory.bytes - end.certificate
                println("KEPT dtls13=$dtls13 $name: $kept bytes and ${end.certificate} of the certificate")
                assertTrue(kept <= 1_000, "$name of dtls13=$dtls13 keeps $kept bytes")
            }
            both.close()
        }
    }

    /** All of it once more, as a network may deliver it. */
    @Test
    fun whatComesAgainChangesNothing() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            val both = Both(dtls13, start)
            both.assertDataFlows()
            val later = start + 10.seconds
            for (end in listOf(both.client, both.server)) {
                end.read.clear()
                for (record in end.heard.toList()) end.hear(record, later).records.forEach { it.freeIfNeeded() }
                assertEquals(emptyList(), end.read)
                assertIs<DtlsState.Established>(end.state)
                assertEquals(null, end.engine.nextDeadline(later))
            }
            both.assertDataFlows()
            both.close()
        }
    }
}

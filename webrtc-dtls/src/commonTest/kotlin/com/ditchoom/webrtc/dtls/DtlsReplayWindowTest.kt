@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * RFC 6347 section 4.1.2.6 and RFC 9147 section 4.5.1: a receiver keeps a window of the record numbers it has accepted and
 * drops a record whose number it has seen. Without it a network that duplicates a datagram, or an attacker who records one, makes
 * the application see the same plaintext twice.
 */
class DtlsReplayWindowTest {
    private val epoch = Instant.fromEpochSeconds(0)

    private fun bytesOf(buffer: ReadBuffer): ByteArray = ByteArray(buffer.remaining()) { buffer.readByte() }

    private fun copy(bytes: ByteArray): ReadBuffer {
        val b = BufferFactory.managed().allocate(bytes.size, ByteOrder.BIG_ENDIAN)
        bytes.forEach { b.writeByte(it) }
        b.resetForRead()
        return b
    }

    private fun establishedPair(dtls13: Boolean): Pair<DtlsEngine, DtlsEngine> {
        val client = DtlsEngine(DtlsConfig(random = Random(1), enableDtls13 = dtls13))
        val server = DtlsEngine(DtlsConfig(random = Random(2), enableDtls13 = dtls13))
        var toServer = client.start(DtlsRole.Client, epoch).records
        server.start(DtlsRole.Server, epoch)
        var clientState: DtlsState = DtlsState.Handshaking
        var serverState: DtlsState = DtlsState.Handshaking
        repeat(20) {
            val s = toServer.map { server.onDatagram(it, epoch) }
            s.lastOrNull()?.let { serverState = it.state }
            val c = s.flatMap { it.records }.map { client.onDatagram(it, epoch) }
            c.lastOrNull()?.let { clientState = it.state }
            toServer = c.flatMap { it.records }
            if (clientState is DtlsState.Established && serverState is DtlsState.Established) return client to server
        }
        error("handshake did not finish")
    }

    private fun duplicateIsDroppedOnce(dtls13: Boolean) {
        val (client, server) = establishedPair(dtls13)
        val sent = client.send(copy(byteArrayOf(1, 2, 3, 4)), epoch).records.single()
        val wire = bytesOf(sent)
        val first = server.onDatagram(copy(wire), epoch).applicationData.map { bytesOf(it).toList() }
        val second = server.onDatagram(copy(wire), epoch).applicationData.map { bytesOf(it).toList() }
        assertEquals(listOf(listOf<Byte>(1, 2, 3, 4)), first)
        assertTrue(second.isEmpty(), "the same record number delivered again: $second")
    }

    private fun anEarlierRecordStillInsideTheWindowIsAcceptedOnce(dtls13: Boolean) {
        val (client, server) = establishedPair(dtls13)
        val wires = (0 until 3).map { bytesOf(client.send(copy(byteArrayOf(it.toByte())), epoch).records.single()) }
        // delivered 2, 0, 1, then 1 again
        val got =
            listOf(2, 0, 1, 1).map { i ->
                server.onDatagram(copy(wires[i]), epoch).applicationData.map { bytesOf(it).single().toInt() }
            }
        assertEquals(listOf(listOf(2), listOf(0), listOf(1), emptyList()), got)
    }

    @Test fun dtls12DuplicateRecordIsDroppedOnce() = duplicateIsDroppedOnce(dtls13 = false)

    @Test fun dtls13DuplicateRecordIsDroppedOnce() = duplicateIsDroppedOnce(dtls13 = true)

    @Test fun dtls12ReorderedRecordsAreEachAcceptedOnce() = anEarlierRecordStillInsideTheWindowIsAcceptedOnce(dtls13 = false)

    @Test fun dtls13ReorderedRecordsAreEachAcceptedOnce() = anEarlierRecordStillInsideTheWindowIsAcceptedOnce(dtls13 = true)
}

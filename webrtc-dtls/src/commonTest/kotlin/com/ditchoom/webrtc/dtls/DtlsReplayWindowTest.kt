@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * RFC 6347 section 4.1.2.6 and RFC 9147 section 4.5.1: a receiver keeps a window of the record numbers it has accepted and
 * drops a record whose number it has seen. Without it a network that duplicates a datagram makes the
 * application see the same plaintext twice.
 */
class DtlsReplayWindowTest {
    private val epoch = Instant.fromEpochSeconds(0)

    private fun bytesOf(buffer: ReadBuffer): ByteArray = ByteArray(buffer.remaining()) { buffer.readByte() }

    private fun copy(bytes: ByteArray): ReadBuffer {
        val b = BufferFactory.managed().allocate(bytes.size.bytes, ByteOrder.BIG_ENDIAN)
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
        if (!engineCryptoAvailable()) return // Node has no blocking crypto, so no engine; ReplayWindowTest covers the window there
        val (client, server) = establishedPair(dtls13)
        val sent = client.send(copy(byteArrayOf(1, 2, 3, 4)), epoch).records.single()
        val wire = bytesOf(sent)
        val first = server.onDatagram(copy(wire), epoch).applicationData.map { bytesOf(it).toList() }
        val second = server.onDatagram(copy(wire), epoch).applicationData.map { bytesOf(it).toList() }
        assertEquals(listOf(listOf<Byte>(1, 2, 3, 4)), first)
        assertTrue(second.isEmpty(), "the same record number delivered again: $second")
    }

    private fun anEarlierRecordStillInsideTheWindowIsAcceptedOnce(dtls13: Boolean) {
        if (!engineCryptoAvailable()) return
        val (client, server) = establishedPair(dtls13)
        val wires = (0 until 3).map { bytesOf(client.send(copy(byteArrayOf(it.toByte())), epoch).records.single()) }
        // delivered 2, 0, 1, then 1 again
        val got =
            listOf(2, 0, 1, 1).map { i ->
                server.onDatagram(copy(wires[i]), epoch).applicationData.map { bytesOf(it).single().toInt() }
            }
        assertEquals(listOf(listOf(2), listOf(0), listOf(1), emptyList()), got)
    }

    /**
     * The peer's last flight is lost, so we time out and send our flight again: the same messages under new record numbers.
     * The window has to let them through, or the peer would never learn that its flight has to be sent again.
     */
    private fun aRetransmittedFlightIsAccepted(dtls13: Boolean) {
        if (!engineCryptoAvailable()) return
        val client = DtlsEngine(DtlsConfig(random = Random(1), enableDtls13 = dtls13))
        val server = DtlsEngine(DtlsConfig(random = Random(2), enableDtls13 = dtls13))
        server.start(DtlsRole.Server, epoch)
        val hello = client.start(DtlsRole.Client, epoch).records
        val serverFlight = hello.flatMap { server.onDatagram(it, epoch).records }
        val clientFlight = serverFlight.flatMap { client.onDatagram(it, epoch).records }
        // DTLS 1.3 ends with the client's flight, DTLS 1.2 with the server's. Lose that one.
        val (finished, waiting, lost) =
            if (dtls13) {
                Triple(client, server, clientFlight)
            } else {
                Triple(server, client, clientFlight.flatMap { server.onDatagram(it, epoch).records })
            }
        assertTrue(lost.isNotEmpty(), "the last flight was sent")

        val later = checkNotNull(waiting.nextDeadline(epoch)) { "the waiting side has a retransmission timer" }
        val again = waiting.onTimeout(later).records
        assertTrue(again.isNotEmpty(), "the waiting side sends its flight again")
        val lastFlightAgain = again.flatMap { finished.onDatagram(it, later).records }
        assertEquals(lost.size, lastFlightAgain.size, "the finished side answers with its whole last flight")
        val state = lastFlightAgain.map { waiting.onDatagram(it, later).state }.last()
        assertTrue(state is DtlsState.Established, "established by the retransmitted flight, was $state")

        val data = finished.send(copy(byteArrayOf(5)), later).records.single()
        assertEquals(listOf(5), waiting.onDatagram(data, later).applicationData.map { bytesOf(it).single().toInt() })
        client.close()
        server.close()
    }

    @Test fun dtls12RetransmittedFlightIsAccepted() = aRetransmittedFlightIsAccepted(dtls13 = false)

    @Test fun dtls13RetransmittedFlightIsAccepted() = aRetransmittedFlightIsAccepted(dtls13 = true)

    @Test fun dtls12DuplicateRecordIsDroppedOnce() = duplicateIsDroppedOnce(dtls13 = false)

    @Test fun dtls13DuplicateRecordIsDroppedOnce() = duplicateIsDroppedOnce(dtls13 = true)

    @Test fun dtls12ReorderedRecordsAreEachAcceptedOnce() = anEarlierRecordStillInsideTheWindowIsAcceptedOnce(dtls13 = false)

    @Test fun dtls13ReorderedRecordsAreEachAcceptedOnce() = anEarlierRecordStillInsideTheWindowIsAcceptedOnce(dtls13 = true)
}

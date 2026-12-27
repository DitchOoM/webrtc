@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** A message that arrived once must not have to arrive again, and one that is lost often still gets through in time. */
class DtlsRepeatedLossTest {
    private val start = Instant.fromEpochSeconds(0)

    private enum class To { Client, Server }

    /** A datagram on its way: the [attempt]-th time its sender sends the record at [position] of its flight. */
    private class Sent(
        val to: To,
        val flightSize: Int,
        val position: Int,
        val attempt: Int,
    )

    /** The time until both ends are established, or a failure. [lost] decides per datagram; delivery takes no time. */
    private fun handshake(
        dtls13: Boolean,
        lost: (Sent) -> Boolean,
    ): Duration {
        val client = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), enableDtls13 = dtls13, random = Random(1)))
        val server = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), enableDtls13 = dtls13, random = Random(2)))
        val queue = ArrayDeque<Pair<To, ReadBuffer>>()
        val attempts = HashMap<Pair<To, Int>, Int>()
        var now = start
        var clientState: DtlsState = DtlsState.Handshaking
        var serverState: DtlsState = DtlsState.Handshaking

        fun ship(
            to: To,
            step: DtlsStep,
        ) {
            if (to == To.Server) clientState = step.state else serverState = step.state
            if (step.records.isEmpty()) return
            // From its second repetition on, a client's second flight of DTLS 1.2 has the ClientHello before it.
            val again = if (!dtls13 && to == To.Server && step.records.size == CLIENT_FLIGHT_12 + 1) 1 else 0
            val size = step.records.size - again
            val attempt = (attempts[to to size] ?: 0) + 1
            attempts[to to size] = attempt
            step.records.forEachIndexed { i, record -> if (i < again || !lost(Sent(to, size, i - again, attempt))) queue += to to record }
        }

        try {
            ship(To.Server, client.start(DtlsRole.Client, now))
            server.start(DtlsRole.Server, now)
            while (true) {
                while (queue.isNotEmpty()) {
                    val (to, datagram) = queue.removeFirst()
                    if (to ==
                        To.Server
                    ) {
                        ship(To.Client, server.onDatagram(datagram, now))
                    } else {
                        ship(To.Server, client.onDatagram(datagram, now))
                    }
                }
                if (clientState is DtlsState.Established && serverState is DtlsState.Established) return now - start
                val next = listOfNotNull(client.nextDeadline(now), server.nextDeadline(now)).minOrNull()
                now = checkNotNull(next) { "no timer: client $clientState, server $serverState" }
                assertTrue(now - start < LIMIT, "not established within $LIMIT")
                if (client.nextDeadline(now)?.let { it <= now } == true) ship(To.Server, client.onTimeout(now))
                if (server.nextDeadline(now)?.let { it <= now } == true) ship(To.Client, server.onTimeout(now))
            }
        } finally {
            client.close()
            server.close()
        }
    }

    /** The flight arrives without its first message, the ServerHello; later the ServerHello arrives alone. */
    @Test
    fun a_dtls13_client_keeps_the_flight_that_overtakes_the_server_hello() {
        if (!engineCryptoAvailable()) return
        val took =
            handshake(dtls13 = true) { sent ->
                sent.to == To.Client && sent.flightSize == SERVER_FLIGHT_13 && (sent.position == 0) == (sent.attempt == 1)
            }
        assertTrue(took <= 1.seconds, "one repetition is enough, took $took")
    }

    /** The client's flight arrives without its ClientKeyExchange; later that arrives alone. */
    @Test
    fun a_dtls12_server_keeps_the_finished_that_overtakes_the_key_exchange() {
        if (!engineCryptoAvailable()) return
        val took =
            handshake(dtls13 = false) { sent ->
                sent.to == To.Server && sent.flightSize == CLIENT_FLIGHT_12 && (sent.position == 1) == (sent.attempt == 1)
            }
        assertTrue(took <= 1.seconds, "one repetition is enough, took $took")
    }

    /** Each message in turn is lost the first seven times it is sent. */
    @Test
    fun a_message_lost_seven_times_still_arrives_in_time() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            val flights =
                if (dtls13) {
                    listOf(To.Server to 1, To.Client to SERVER_FLIGHT_13, To.Server to CLIENT_FLIGHT_13)
                } else {
                    listOf(To.Server to 1, To.Client to SERVER_FLIGHT_12, To.Server to CLIENT_FLIGHT_12, To.Client to 2)
                }
            for ((to, size) in flights) {
                for (position in 0 until size) {
                    handshake(dtls13) { it.to == to && it.flightSize == size && it.position == position && it.attempt <= 7 }
                }
            }
        }
    }

    /** What waits for keys is unauthenticated input, so it is limited, and it does not stand in the way of the real flight. */
    @Test
    fun records_that_wait_for_keys_are_limited() {
        if (!engineCryptoAvailable()) return
        val record13 =
            List(1200) {
                if (it == 0) {
                    0x2E
                } else if (it == 3) {
                    (1195 shr 8)
                } else if (it == 4) {
                    (1195 and 0xFF)
                } else {
                    it and 0xFF
                }
            }
        val body = 1200 - 13
        val record12 = List(1200) { listOf(22, 0xFE, 0xFD, 0, 1, 0, 0, 0, 0, 0, 0, body shr 8, body and 0xFF).getOrElse(it) { 7 } }
        for ((dtls13, bytes) in listOf(true to record13, false to record12)) {
            var held = 0L
            val factory =
                object : BufferFactory by BufferFactory.managed() {
                    override fun allocate(
                        size: ByteCount,
                        byteOrder: ByteOrder,
                    ) = BufferFactory.managed().allocate(size, byteOrder).also { if (it.remaining() >= 1000) held += it.remaining() }
                }
            val client = DtlsEngine(DtlsConfig(bufferFactory = factory, enableDtls13 = dtls13, random = Random(1)))
            client.start(DtlsRole.Client, start)
            val before = held
            repeat(1000) {
                val junk = BufferFactory.managed().allocate(bytes.size.bytes, ByteOrder.BIG_ENDIAN)
                bytes.forEach { b -> junk.writeByte(b.toByte()) }
                junk.resetForRead()
                assertIs<DtlsState.Handshaking>(client.onDatagram(junk, start).state)
            }
            assertTrue(held - before <= 40_000, "1.3=$dtls13: ${held - before} bytes for records without keys")
            client.close()
        }
        assertEquals(1200, record13.size)
    }

    /** Whatever ends the handshake, the memory of the waiting records comes back. */
    @Test
    fun waiting_records_are_given_back_in_every_ending() {
        if (!engineCryptoAvailable()) return
        for (ending in listOf("closed", "refused", "established")) {
            val memory = LeakTrackingFactory()
            val client = DtlsEngine(DtlsConfig(bufferFactory = memory, random = Random(1)))
            val server = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), random = Random(2)))
            server.start(DtlsRole.Server, start)
            val hello = client.start(DtlsRole.Client, start).records.single()
            val flight = server.onDatagram(hello, start).records
            hello.freeIfNeeded()
            for (record in flight.drop(1)) client.onDatagram(record, start)
            assertTrue(memory.outstandingChunks > 0)
            when (ending) {
                "established" ->
                    client.onDatagram(flight.first(), start).let { step ->
                        assertIs<DtlsState.Established>(step.state)
                        step.records.forEach { it.freeIfNeeded() }
                    }
                // A ServerHello that selects a cipher suite we never offered.
                "refused" -> {
                    val wrong = flight.first()
                    wrong.setSuite()
                    assertIs<DtlsState.Handshaking>(client.onDatagram(wrong, start).state)
                    assertEquals(DtlsEnd.Failed.Peer.NotAgreed.NothingFits, client.whyUnfinished)
                }
            }
            client.close()
            server.close()
            memory.assertNoLeaks("a handshake that is $ending while records waited")
            memory.assertPoolDrained("a handshake that is $ending while records waited")
        }
    }

    /** record header 13, handshake header 12, version 2, random 32, empty session id 1: then the cipher suite. */
    private fun ReadBuffer.setSuite() = (this as WriteBuffer).set(13 + 12 + 2 + 32 + 1, 0x7F.toByte())

    /** Records without keys fill their limit after or before the peer's real ones. */
    @Test
    fun records_of_others_do_not_displace_the_ones_that_wait() {
        if (!engineCryptoAvailable()) return
        for (floodFirst in listOf(false, true)) {
            val client = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), random = Random(1)))
            val server = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), random = Random(2)))
            server.start(DtlsRole.Server, start)
            val flight = server.onDatagram(client.start(DtlsRole.Client, start).records.single(), start).records

            fun flood() =
                repeat(100) {
                    client.onDatagram(buffer(List(1200) { i -> listOf(0x2E, 0, 0, 1195 shr 8, 1195 and 0xFF).getOrElse(i) { 9 } }), start)
                }
            if (floodFirst) flood()
            for (record in flight.drop(1)) client.onDatagram(record, start)
            if (!floodFirst) flood()
            val state = client.onDatagram(flight.first(), start).state
            if (floodFirst) {
                // There was no room for the real ones: the server's next repetition brings them, as without any waiting.
                assertIs<DtlsState.Handshaking>(state)
                val later = checkNotNull(server.nextDeadline(start))
                assertIs<DtlsState.Established>(
                    server
                        .onTimeout(later)
                        .records
                        .map { client.onDatagram(it, later).state }
                        .last(),
                )
            } else {
                assertIs<DtlsState.Established>(state)
            }
            client.close()
            server.close()
        }
    }

    private fun buffer(bytes: List<Int>): ReadBuffer {
        val b = BufferFactory.managed().allocate(bytes.size.bytes, ByteOrder.BIG_ENDIAN)
        bytes.forEach { b.writeByte(it.toByte()) }
        b.resetForRead()
        return b
    }

    private companion object {
        val LIMIT = 30.seconds
        const val SERVER_FLIGHT_13 = 6
        const val CLIENT_FLIGHT_13 = 3
        const val SERVER_FLIGHT_12 = 5
        const val CLIENT_FLIGHT_12 = 5
    }
}

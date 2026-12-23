@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * A flight that comes again makes a side repeat its own, and that must not go on for ever. Here everything arrives more than once and out of order, some
 * of it not at all, and then all of it once more when the handshake is long over.
 */
class NothingEchoesTest {
    private enum class To { Client, Server }

    private class Underway(
        val at: Instant,
        val to: To,
        val datagram: ReadBuffer,
    )

    private fun copyOf(of: ReadBuffer): ReadBuffer {
        val copy = BufferFactory.managed().allocate(of.remaining().bytes, ByteOrder.BIG_ENDIAN)
        for (i in 0 until of.remaining()) copy.writeByte(of.get(of.position() + i))
        copy.resetForRead()
        return copy
    }

    @Test
    fun aHandshakeAndEverythingOfItAgain() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            for (copies in listOf(1, 2, 4)) {
                for (seed in 1..6) {
                    val random = Random(seed)
                    var now = Instant.fromEpochSeconds(0)
                    val client =
                        DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), enableDtls13 = dtls13, random = Random(seed)))
                    val server =
                        DtlsEngine(
                            DtlsConfig(
                                bufferFactory = BufferFactory.managed(),
                                enableDtls13 = dtls13,
                                random =
                                    Random(
                                        seed + 9,
                                    ),
                            ),
                        )
                    val wire = ArrayList<Underway>()
                    val all = ArrayList<Underway>()
                    var sent = 0
                    var state: Map<To, DtlsState> = emptyMap()

                    fun ship(
                        to: To,
                        step: DtlsStep,
                    ) {
                        state = state + (to to step.state)
                        for (record in step.records) {
                            check(++sent < 100) { "no end: 1.3 $dtls13, $copies copies, seed $seed" }
                            repeat(copies) {
                                val one = Underway(now + random.nextInt(5, 60).milliseconds, to, copyOf(record))
                                all += one
                                if (random.nextInt(10) >= seed % 3) wire += one
                            }
                        }
                    }

                    fun run(until: Instant) {
                        while (true) {
                            val next =
                                (wire.map { it.at } + listOfNotNull(client.nextDeadline(now), server.nextDeadline(now))).minOrNull()
                            if (next == null || next > until) break
                            now = maxOf(now, next)
                            val due = wire.filter { it.at <= now }.sortedBy { it.at }
                            wire -= due.toSet()
                            for (one in due) {
                                if (one.to == To.Server) {
                                    ship(To.Client, server.onDatagram(copyOf(one.datagram), now))
                                } else {
                                    ship(To.Server, client.onDatagram(copyOf(one.datagram), now))
                                }
                            }
                            if (client.nextDeadline(now)?.let { it <= now } == true) ship(To.Server, client.onTimeout(now))
                            if (server.nextDeadline(now)?.let { it <= now } == true) ship(To.Client, server.onTimeout(now))
                        }
                        now = until
                    }
                    server.start(DtlsRole.Server, now)
                    ship(To.Server, client.start(DtlsRole.Client, now))
                    run(now + 30.seconds)
                    for (side in To.entries) assertIs<DtlsState.Established>(state[side], "1.3 $dtls13, $copies copies, seed $seed")
                    val handshake = sent
                    // Three flights of at most seven records, and a loss repeats one of them.
                    assertTrue(handshake <= 30, "$handshake records: 1.3 $dtls13, $copies copies, seed $seed")
                    val again = all.toList()
                    for (one in again) wire += Underway(now + 10.milliseconds, one.to, copyOf(one.datagram))
                    run(now + 1.minutes)
                    // Who said the last flight says it once more (RFC 6347 section 4.2.4, RFC 9147 section 5.8), and nobody answers that.
                    assertTrue(
                        sent - handshake <= 4,
                        "${again.size} old records bring ${sent - handshake}: 1.3 $dtls13, $copies copies, seed $seed",
                    )
                    client.close()
                    server.close()
                }
            }
        }
    }
}

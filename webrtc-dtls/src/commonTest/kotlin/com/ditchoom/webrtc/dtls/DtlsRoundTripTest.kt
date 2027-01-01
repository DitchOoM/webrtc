@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** The retransmission timer on paths from a local network to a satellite, with and without loss. */
class DtlsRoundTripTest {
    private val start = Instant.fromEpochSeconds(0)

    private class Flying(
        val at: Instant,
        val order: Int,
        val toServer: Boolean,
        val datagram: ReadBuffer,
    )

    private class Result(
        val establishedAfter: Duration?,
        val datagrams: Int,
    )

    /** Runs until [quiet] after both ends are established, so an unnecessary repetition would show. */
    private fun run(
        dtls13: Boolean,
        roundTrip: Duration,
        quiet: Duration,
        lost: (toServer: Boolean) -> Boolean,
    ): Result {
        val client = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), enableDtls13 = dtls13, random = Random(1)))
        val server = DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), enableDtls13 = dtls13, random = Random(2)))
        val flying = ArrayList<Flying>()
        var sent = 0
        var now = start
        var clientState: DtlsState = DtlsState.Handshaking
        var serverState: DtlsState = DtlsState.Handshaking

        fun ship(
            fromClient: Boolean,
            step: DtlsStep,
        ) {
            if (fromClient) clientState = step.state else serverState = step.state
            for (record in step.records) {
                sent++
                if (!lost(fromClient)) flying += Flying(now + roundTrip / 2, sent, fromClient, record)
            }
        }

        var established: Instant? = null
        try {
            ship(true, client.start(DtlsRole.Client, now))
            server.start(DtlsRole.Server, now)
            while (now - start < 30.seconds) {
                val due = flying.filter { it.at <= now }.sortedBy { it.order }
                flying.removeAll(due)
                for (it in due) {
                    if (it.toServer) {
                        ship(
                            false,
                            server.onDatagram(it.datagram, now),
                        )
                    } else {
                        ship(true, client.onDatagram(it.datagram, now))
                    }
                }
                if (client.nextDeadline(now)?.let { it <= now } == true) ship(true, client.onTimeout(now))
                if (server.nextDeadline(now)?.let { it <= now } == true) ship(false, server.onTimeout(now))
                if (established == null && clientState is DtlsState.Established && serverState is DtlsState.Established) established = now
                if (established != null && now - established >= quiet) break
                val next = listOfNotNull(client.nextDeadline(now), server.nextDeadline(now), flying.minOfOrNull { it.at }).minOrNull()
                now = next ?: (checkNotNull(established) { "no timer: client $clientState, server $serverState" } + quiet)
            }
            return Result(established?.let { it - start }, sent)
        } finally {
            client.close()
            server.close()
        }
    }

    @Test
    fun without_loss_no_flight_is_sent_twice() {
        if (!engineCryptoAvailable()) return
        for (roundTrip in ROUND_TRIPS + 0.milliseconds + 950.milliseconds) {
            assertEquals(1 + 6 + 3, run(dtls13 = true, roundTrip, quiet = 10.seconds) { false }.datagrams, "DTLS 1.3 at $roundTrip")
            assertEquals(1 + 5 + 5 + 2, run(dtls13 = false, roundTrip, quiet = 10.seconds) { false }.datagrams, "DTLS 1.2 at $roundTrip")
        }
    }

    /** Above one second the timer fires before the answer can be there. That costs repetitions, but they end with the handshake. */
    @Test
    fun two_finished_peers_stop_sending_also_on_a_path_slower_than_the_timer() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            for (roundTrip in listOf(1500.milliseconds, 3.seconds)) {
                val soon = run(dtls13, roundTrip, quiet = roundTrip * 3) { false }.datagrams
                val later = run(dtls13, roundTrip, quiet = 18.seconds) { false }.datagrams
                assertEquals(soon, later, "1.3=$dtls13 at $roundTrip: still sending long after the handshake")
            }
        }
    }

    /** Every fifth datagram is lost, never two in a row in one direction. */
    private fun withLossEveryHandshakeIsDoneWithinTheLimit(
        dtls13: Boolean,
        roundTrip: Duration,
    ) {
        if (!engineCryptoAvailable()) return
        val slow =
            (0 until SEEDS).filter { seed ->
                val random = Random(seed)
                val lostBefore = booleanArrayOf(false, false)
                run(dtls13, roundTrip, quiet = Duration.ZERO) { toServer ->
                    val direction = if (toServer) 0 else 1
                    (random.nextDouble() < 0.2 && !lostBefore[direction]).also { lostBefore[direction] = it }
                }.establishedAfter == null
            }
        assertTrue(slow.isEmpty(), "1.3=$dtls13 at $roundTrip: ${slow.size} of $SEEDS not established, seeds $slow")
    }

    // A test for each version and each round trip: all six together were a minute or more on a slow runner, and longer than a browser's thread may be held.

    @Test
    fun with_loss_every_handshake_is_done_within_the_limit_dtls13_at_20_ms() = withLossEveryHandshakeIsDoneWithinTheLimit(true, 20.milliseconds)

    @Test
    fun with_loss_every_handshake_is_done_within_the_limit_dtls13_at_300_ms() = withLossEveryHandshakeIsDoneWithinTheLimit(true, 300.milliseconds)

    @Test
    fun with_loss_every_handshake_is_done_within_the_limit_dtls13_at_800_ms() = withLossEveryHandshakeIsDoneWithinTheLimit(true, 800.milliseconds)

    @Test
    fun with_loss_every_handshake_is_done_within_the_limit_dtls12_at_20_ms() = withLossEveryHandshakeIsDoneWithinTheLimit(false, 20.milliseconds)

    @Test
    fun with_loss_every_handshake_is_done_within_the_limit_dtls12_at_300_ms() = withLossEveryHandshakeIsDoneWithinTheLimit(false, 300.milliseconds)

    @Test
    fun with_loss_every_handshake_is_done_within_the_limit_dtls12_at_800_ms() = withLossEveryHandshakeIsDoneWithinTheLimit(false, 800.milliseconds)

    @Test
    fun the_tests_above_are_the_round_trips_there_are() = assertEquals(listOf(20.milliseconds, 300.milliseconds, 800.milliseconds), ROUND_TRIPS)

    private companion object {
        val ROUND_TRIPS = listOf(20.milliseconds, 300.milliseconds, 800.milliseconds)
        const val SEEDS = 400
    }
}

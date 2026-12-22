@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sctp.association

import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * What arrives makes us answer, and an answer must not bring the next one for ever. The network here duplicates, reorders and is silent for a while, and
 * what both sides send for one message has a bound.
 */
class NothingEchoesTest {
    private val options = SctpSendOptions(StreamId(0), PayloadProtocolId.WebRtcBinary)

    private class Counted(
        val sim: SctpSim,
    ) {
        var datagrams = 0
        var silent = false

        init {
            sim.dropFilter = {
                if (!silent) datagrams++
                check(datagrams <= MOST) { "$datagrams datagrams, and no end" }
                silent
            }
        }

        fun during(time: Duration): Int {
            val before = datagrams
            sim.runUntil(sim.now + time)
            return datagrams - before
        }
    }

    private fun connected(
        seed: Long,
        impairment: Impairment,
    ) = Counted(
        SctpSim(seedA = seed * 2 + 1, seedB = seed * 2 + 2, impairment = Impairment(delay = 20.milliseconds)).also {
            it.associateA()
            it.run()
            it.impairment = impairment
        },
    )

    private fun impairmentOf(seed: Long) =
        Impairment(lossRate = (seed % 3) * 0.05, duplicateRate = 0.25 * (1 + seed % 4), delay = 10.milliseconds, jitter = 60.milliseconds)

    @Test
    fun messagesOnBothSidesWithASilenceInTheMiddle() {
        for (seed in 0L until SMOKE_SEEDS) {
            val c = connected(seed, impairmentOf(seed))
            repeat(MESSAGES) { i ->
                c.silent = i in 50..130
                c.sim.post(true, SctpEvent.SendMessage(options, payload(12)))
                c.sim.post(false, SctpEvent.SendMessage(options, payload(12)))
                c.during(50.milliseconds)
            }
            c.during(60.seconds)
            assertEquals(MESSAGES, c.sim.inboxA.size, "seed $seed")
            assertEquals(MESSAGES, c.sim.inboxB.size, "seed $seed")
            assertEquals(0, c.during(60.seconds), "seed $seed: nothing is left to say")
        }
    }

    /** The first request resets a stream, the second closes: each is answered, and an answer is answered no more. */
    @Test
    fun resetsAndAShutdown() {
        for (seed in 0L until SMOKE_SEEDS) {
            val c = connected(seed, impairmentOf(seed))
            c.sim.post(true, SctpEvent.SendMessage(options, payload(12)))
            c.sim.post(true, SctpEvent.ResetStreams(StreamResetScope.Streams(setOf(StreamId(0)))))
            c.sim.post(false, SctpEvent.ResetStreams(StreamResetScope.Streams(setOf(StreamId(0)))))
            c.during(60.seconds)
            c.sim.post(true, SctpEvent.Shutdown)
            c.sim.post(false, SctpEvent.Shutdown)
            c.during(60.seconds)
            assertTrue(c.datagrams <= 40, "seed $seed: ${c.datagrams} datagrams")
            assertEquals(0, c.during(60.seconds))
        }
    }

    private companion object {
        const val MESSAGES = 200

        /** Each message once and, where it was lost, once more, and an acknowledgement for each of the two. */
        const val MOST = MESSAGES * 2 * 4
    }
}

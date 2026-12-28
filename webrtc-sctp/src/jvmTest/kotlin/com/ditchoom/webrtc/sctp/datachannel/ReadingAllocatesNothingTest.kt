package com.ditchoom.webrtc.sctp.datachannel

import com.sun.management.ThreadMXBean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Handing a message to the application costs its place in the queue and nothing else, compiled or not. */
class ReadingAllocatesNothingTest {
    private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

    @Test
    fun aHundredThousandMessages() =
        runTest {
            val pair = MachinePair(backgroundScope)
            val client = pair.client()
            val server = pair.server()
            client.open(DataChannelConfig(label = "numbers"))
            val theirs = server.accept()
            val message = InboundDelivery.Unmetered(DataChannelPayload.Text("x"))
            val reads = Reads()

            suspend fun round(): Pair<Long, Long> {
                val before = threads.currentThreadAllocatedBytes
                repeat(MESSAGES) { theirs.deliver(message) }
                val arrived = threads.currentThreadAllocatedBytes
                val reader = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { theirs.receiveEach(reads) }
                val done = threads.currentThreadAllocatedBytes
                reader.cancel()
                return (arrived - before) to (done - arrived)
            }
            round() // whatever is loaded or compiled once
            val (arriving, reading) = round()
            assertEquals(2 * MESSAGES, reads.count)
            assertTrue(arriving < 16L * MESSAGES, "$arriving bytes for $MESSAGES arrivals")
            assertTrue(reading < MESSAGES, "$reading bytes for reading $MESSAGES messages")
        }

    /**
     * The application's block as a class: a suspend lambda makes a continuation for each call, which only the optimising compiler takes away, and when
     * that has happened is the machine's matter. Here what is counted is this library's.
     */
    private class Reads : suspend (DataChannelPayload) -> Unit {
        var count = 0

        override suspend fun invoke(message: DataChannelPayload) {
            count++
        }
    }

    private companion object {
        const val MESSAGES = 100_000
    }
}

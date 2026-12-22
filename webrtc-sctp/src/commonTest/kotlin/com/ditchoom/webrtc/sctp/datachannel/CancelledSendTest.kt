@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A send that returned has handed its message over; one that threw, a cancellation included, has not, and nothing reads its message any more.
 * So whoever gives up with a time limit and sends again does not send twice.
 */
class CancelledSendTest {
    private enum class Told { Returned, Cancelled }

    private class World(
        val net: MachinePair,
        val channel: DataChannelConnection,
        val received: List<String>,
    ) {
        val told = LinkedHashMap<String, Told>()

        suspend fun send(text: String) {
            try {
                channel.send(DataChannelPayload.Text(text))
                told[text] = Told.Returned
            } catch (e: CancellationException) {
                told[text] = Told.Cancelled
                throw e
            }
        }
    }

    private suspend fun TestScope.world(): World {
        val config = SctpConfig(sendBufferHighWaterBytes = 2_000, sendBufferLowWaterBytes = 1_000)
        val net = MachinePair(backgroundScope)
        val client = net.client(config)
        val server = net.server(config)
        val channel = client.open(DataChannelConfig(label = "chat"))
        val incoming = server.accept()
        val received = ArrayList<String>()
        backgroundScope.launch { incoming.receive().collect { received += (it as DataChannelPayload.Text).text.toString() } }
        advanceTimeBy(1_000)
        runCurrent()
        return World(net, channel, received)
    }

    private fun text(i: Int) = "$i".padEnd(1_000, '.')

    @Test
    fun oneThatWaitsForRoomIsNotSent() =
        runTest {
            val w = world()
            w.net.blackholeClientToServer = true
            val senders = List(10) { i -> backgroundScope.launch { w.send(text(i)) }.also { runCurrent() } }
            val waiting = senders.filter { it.isActive }
            assertTrue(waiting.size > 2, "they wait")
            waiting.first().cancel()
            waiting.last().cancel()
            runCurrent()
            w.net.blackholeClientToServer = false
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(10, w.told.size)
            assertEquals(
                List(10) { text(it) }.filter { w.told[it] == Told.Returned },
                w.received,
                "what was said is what arrived, in order",
            )
            assertEquals(8, w.received.size)
        }

    /** Its cancellation runs before the loop's turn, or after it. */
    @Test
    fun oneThatIsCancelledAboutWhenTheLoopTakesItTellsWhatCameOfIt() =
        runTest {
            for ((dispatcher, told) in listOf(
                Dispatchers.Unconfined to Told.Cancelled,
                StandardTestDispatcher(testScheduler) to Told.Returned,
            )) {
                val w = world()
                val sender = backgroundScope.launch(dispatcher, CoroutineStart.UNDISPATCHED) { w.send(text(1)) }
                sender.cancel()
                runCurrent()
                w.send(text(2))
                advanceTimeBy(1_000)
                runCurrent()
                assertEquals(mapOf(text(1) to told, text(2) to Told.Returned), w.told)
                assertEquals(
                    w.told
                        .filterValues { it == Told.Returned }
                        .keys
                        .toList(),
                    w.received,
                )
            }
        }
}

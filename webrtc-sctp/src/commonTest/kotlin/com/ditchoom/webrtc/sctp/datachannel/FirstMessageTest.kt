package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** What was sent on a channel before the association is up. The way takes 50 ms in each direction. */
class FirstMessageTest {
    private suspend fun RecordingListener.say(text: String) =
        waiting.send(DataChannelPayload.Text(text), BufferFactory.Default) { opened() }

    private suspend fun DataChannelConnection.nextText() = (receive().first() as DataChannelPayload.Text).text.toString()

    @Test
    fun itArrivesWithTheCookieEchoAndTheAnswerComesStraightBack() =
        runTest {
            val pair = MachinePair(backgroundScope, delay = 50.milliseconds)
            val client = pair.client()
            val server = pair.server()
            val listener = RecordingListener()
            client.open(DataChannelConfig(label = "chat"), listener)
            val sent = async { listener.say("hello").also { assertEquals(150, currentTime, "sent, and the channel is open") } }
            val channel = server.accept()
            assertEquals("hello", channel.nextText())
            assertEquals(150, currentTime, "INIT, INIT ACK, COOKIE ECHO")
            channel.send("hello yourself")
            assertEquals(WaitingMessages.Outcome.Sent, sent.await())
            assertEquals("hello yourself", listener.connection().nextText())
            assertEquals(200, currentTime)
        }

    /** Whatever is lost on the way, each message arrives once and in order, from both sides. */
    @Test
    fun underLossEveryMessageArrivesOnceAndInOrder() {
        for (seed in 1L..150L) {
            runTest {
                val pair = MachinePair(backgroundScope, lossRate = 0.3, delay = 20.milliseconds, seed = seed)
                val machines = listOf(pair.client(), pair.server())
                val said = (1..5).map { "message $it" }
                val listeners = machines.map { m -> RecordingListener().also { m.open(DataChannelConfig(label = "chat"), it) } }
                for (l in listeners) for (text in said) launch { l.say(text) }
                val heard =
                    machines
                        .map { m ->
                            async {
                                m
                                    .accept()
                                    .receive()
                                    .take(said.size)
                                    .toList()
                            }
                        }.awaitAll()
                for (h in heard) assertEquals(said, h.map { (it as DataChannelPayload.Text).text.toString() }, "seed $seed")
            }
        }
    }
}

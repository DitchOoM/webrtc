package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * RFC 4960 section 9.2, step by step: from the moment an association begins to shut down it takes no more messages, and a send says so.
 * Nothing here waits: each step is held where it is by losing what would lead out of it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SendDuringShutdownTest {
    private enum class Side { Client, Server }

    /** Where the shutdown stands at [side] after [hold] has brought it there and holds it. The client is the one that begins it. */
    private enum class Step(
        val side: Side,
        val state: SctpAssociationState,
        val hold: suspend World.() -> Unit,
    ) {
        /** It waits for its last message to be acknowledged before it says SHUTDOWN. */
        Pending(Side.Client, SctpAssociationState.ShutdownPending, {
            net.blackholeClientToServer = true
            ofClient.send(DataChannelPayload.Text("last"))
            client.shutdown()
        }),
        Sent(Side.Client, SctpAssociationState.ShutdownSent, {
            net.blackholeClientToServer = true
            client.shutdown()
        }),

        /** The other one has heard SHUTDOWN and has a message of its own on the way. */
        Received(Side.Server, SctpAssociationState.ShutdownReceived, {
            net.blackholeServerToClient = true
            ofServer.send(DataChannelPayload.Text("last"))
            client.shutdown()
        }),
        AckSent(Side.Server, SctpAssociationState.ShutdownAckSent, {
            net.blackholeServerToClient = true
            client.shutdown()
        }),
        Done(Side.Client, SctpAssociationState.Closed, { client.shutdown() }),
        DoneByThePeer(Side.Server, SctpAssociationState.Closed, { client.shutdown() }),
        DoneByBothAtOnce(Side.Client, SctpAssociationState.Closed, {
            client.shutdown()
            server.shutdown()
        }),
        DoneByBothAtOnceAtThePeer(Side.Server, SctpAssociationState.Closed, {
            client.shutdown()
            server.shutdown()
        }),
    }

    private class World(
        val net: MachinePair,
        val client: DataChannelMachine,
        val server: DataChannelMachine,
        val ofClient: DataChannelConnection,
        val ofServer: DataChannelConnection,
    ) {
        fun machine(side: Side) = if (side == Side.Client) client else server

        fun channel(side: Side) = if (side == Side.Client) ofClient else ofServer
    }

    private suspend fun TestScope.world(config: SctpConfig = SctpConfig()): World {
        val net = MachinePair(backgroundScope)
        val client = net.client(config, Random(1))
        val server = net.server(config, Random(2))
        val ofClient = client.open(DataChannelConfig(label = "chat"))
        val ofServer = server.accept()
        testScheduler.advanceTimeBy(1_000) // both ends of the opening are acknowledged by then
        runCurrent()
        return World(net, client, server, ofClient, ofServer)
    }

    /** How [call] ended without any time passing. */
    private fun TestScope.answer(call: suspend () -> Unit): Result<Unit> {
        val done = CompletableDeferred<Result<Unit>>()
        backgroundScope.launch { done.complete(runCatching { call() }) }
        runCurrent()
        assertTrue(done.isCompleted, "it answers at once")
        return done.getCompleted()
    }

    @Test
    fun aSendAtAnyStepSaysThatNothingWasSent() =
        runTest {
            for (step in Step.entries) {
                val w = world()
                val at = currentTime
                step.hold(w)
                runCurrent()
                assertEquals(step.state, w.machine(step.side).state.value, "$step")
                assertEquals(at, currentTime, "$step")

                val sent = answer { w.channel(step.side).send(DataChannelPayload.Text("too late")) }
                assertIs<SctpClosedException>(assertNotNull(sent.exceptionOrNull(), "$step: the message is not dropped silently"))

                val opened = answer { w.machine(step.side).open(DataChannelConfig(label = "too late")) }
                assertIs<SctpClosedException>(assertNotNull(opened.exceptionOrNull(), "$step: a channel is not promised either"), "$step")
            }
        }

    /** What was taken before the shutdown is delivered before it is over, and then the channels of both are over. */
    @Test
    fun whatWasTakenBeforeIsDelivered() =
        runTest {
            val w = world()
            for (i in 0 until 20) w.ofClient.send(DataChannelPayload.Text("m$i"))
            w.client.shutdown()
            val received =
                backgroundScope.launch {
                    assertEquals(
                        20,
                        w.ofServer
                            .receive()
                            .toList()
                            .size,
                    )
                }
            val ended = backgroundScope.launch { assertEquals(emptyList(), w.ofClient.receive().toList()) }
            testScheduler.advanceTimeBy(1_000)
            runCurrent()
            assertTrue(received.isCompleted && ended.isCompleted, "both channels are over")
            assertEquals(SctpAssociationState.Closed, w.client.state.value)
            assertEquals(SctpAssociationState.Closed, w.server.state.value)
        }

    /** The association has not seen the message of a sender that waits for room, and an association that shuts down takes no more. */
    @Test
    fun aSenderThatWaitsForRoomIsToldAtOnceThatItsMessageIsNotSent() =
        runTest {
            val w = world(SctpConfig(sendBufferHighWaterBytes = 2_000, sendBufferLowWaterBytes = 1_000))
            w.net.blackholeClientToServer = true
            val results = ArrayList<Result<Unit>>()
            backgroundScope.launch {
                for (i in 0 until 10) results += runCatching { w.ofClient.send(DataChannelPayload.Text("m".repeat(1_000))) }
            }
            runCurrent()
            val before = results.size
            assertTrue(results.all { it.isSuccess } && w.client.parkedSenders == 1)
            w.client.shutdown()
            runCurrent()
            assertEquals(10, results.size)
            for (r in results.drop(before)) assertIs<SctpClosedException>(r.exceptionOrNull())
            w.net.blackholeClientToServer = false
            val received =
                backgroundScope.async {
                    w.ofServer
                        .receive()
                        .toList()
                        .size
                }
            testScheduler.advanceTimeBy(60_000)
            runCurrent()
            assertEquals(before, received.await(), "what was taken arrives, and nothing else")
        }
}

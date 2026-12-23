package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.sctp.LeakTrackingFactory
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** A reader that is cancelled takes no message with it: the next one gets it, and nothing is left when all are read. */
@OptIn(ExperimentalCoroutinesApi::class)
class CancelledReaderTest {
    /** Runs what is resumed on it only when told, so a test decides what happens between a resumption and its running. */
    private class Hand : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            waiting += block
        }

        fun run() {
            while (true) (waiting.removeFirstOrNull() ?: return).run()
        }
    }

    private class World(
        val test: TestScope,
        val server: DataChannelMachine,
        val ours: DataChannelConnection,
        val theirs: DataChannelConnection,
    ) {
        val got = ArrayList<Int>()

        suspend fun send(vararg messages: Int) {
            for (m in messages) {
                val buffer = BufferFactory.managed().allocate(SIZE.bytes, ByteOrder.BIG_ENDIAN)
                repeat(SIZE) { buffer.writeByte(m.toByte()) }
                buffer.resetForRead()
                ours.send(buffer)
            }
            repeat(40) { test.runCurrent() }
        }

        fun read(payload: DataChannelPayload) {
            got += payload.expectBinary().readByte().toInt()
            payload.release()
        }
    }

    private fun world(test: suspend World.() -> Unit) =
        runTest {
            val memory = LeakTrackingFactory()
            val pair = MachinePair(backgroundScope)
            val client = pair.client()
            val server = pair.server(SctpConfig(bufferFactory = memory))
            val ours = client.open(DataChannelConfig(label = "numbers"))
            val world = World(this, server, ours, server.accept())
            world.test()
            repeat(40) { runCurrent() }
            assertEquals(0L, server.outstandingReceiveBytes, "the window is whole again")
            pair.cutWire()
            testScheduler.advanceUntilIdle()
            memory.assertPoolDrained("the reader's side")
        }

    @Test
    fun cancelledInItsBlockItLeavesTheNextMessageToTheNextReader() =
        world {
            send(1, 2, 3)
            test.backgroundScope
                .launch {
                    theirs.receiveEach {
                        read(it)
                        coroutineContext.job.cancel()
                    }
                }.join()
            assertEquals(listOf(1), got)
            test.backgroundScope.launch { theirs.receiveEach(::read) }
            test.runCurrent()
            assertEquals(listOf(1, 2, 3), got)
        }

    @Test
    fun cancelledBetweenTheArrivalAndItsTurnItLeavesTheMessageToTheNextReader() =
        world {
            val hand = Hand()
            val reader = test.backgroundScope.launch(hand) { theirs.receiveEach(::read) }
            hand.run()
            send(1)
            reader.cancel()
            hand.run()
            assertEquals(emptyList(), got)
            send(2)
            test.backgroundScope.launch { theirs.receiveEach(::read) }
            test.runCurrent()
            assertEquals(listOf(1, 2), got)
        }

    /** The other reader waits already, and only the one that was woken knew of the message. */
    @Test
    fun aReaderThatWaitsBesideTheCancelledOneGetsTheMessage() =
        world {
            val hand = Hand()
            val reader = test.backgroundScope.launch(hand) { theirs.receiveEach(::read) }
            hand.run()
            test.backgroundScope.launch { theirs.receiveEach(::read) }
            test.runCurrent()
            send(1)
            reader.cancel()
            hand.run()
            test.runCurrent()
            assertEquals(listOf(1), got)
        }

    /** One reader stays in its block, and what came with its message does not wait for that. */
    @Test
    fun twoReadersShareWhatComesAtOnce() =
        world {
            val hand = Hand()
            val readers =
                List(2) {
                    test.backgroundScope.launch(hand) {
                        theirs.receiveEach { message ->
                            read(message)
                            awaitCancellation()
                        }
                    }
                }
            hand.run()
            send(1, 2)
            hand.run()
            assertEquals(listOf(1, 2), got)
            for (reader in readers) reader.cancel()
            hand.run()
        }

    private companion object {
        const val SIZE = 200
    }
}

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.sctp.LeakTrackingFactory
import com.ditchoom.webrtc.sctp.association.SctpConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The application closes a channel in the moment in which its loop has ended it and not told anybody yet. */
@OptIn(ExperimentalCoroutinesApi::class)
class ClosedAsItEndsTest {
    private class ClosesWhenTold : ChannelListener {
        override val bufferedAmount = MutableStateFlow(BufferedAmount.ZERO)
        override val waiting = WaitingMessages()
        val connection = CompletableDeferred<DataChannelConnection>()
        val ended = ArrayList<ChannelEnding>()

        override fun onOpened(connection: DataChannelConnection) {
            this.connection.complete(connection)
        }

        override fun onClosed(ending: ChannelEnding) {
            ended += ending
            connection.getCompleted().close()
        }

        override fun onNothingUnread() = Unit
    }

    @Test
    fun whatIsUnreadIsGivenBack() =
        runTest {
            val memory = LeakTrackingFactory()
            val pair = MachinePair(backgroundScope)
            val client = pair.client(SctpConfig(bufferFactory = memory))
            val server = pair.server()
            val listener = ClosesWhenTold()
            client.open(DataChannelConfig(label = "numbers"), listener)
            val theirs = server.accept()
            repeat(3) {
                val buffer = BufferFactory.managed().allocate(200.bytes, ByteOrder.BIG_ENDIAN)
                repeat(200) { buffer.writeByte(1) }
                buffer.resetForRead()
                theirs.send(buffer)
            }
            repeat(40) { runCurrent() }
            assertTrue(client.outstandingReceiveBytes > 0, "nothing was unread")
            theirs.close()
            repeat(40) { runCurrent() }
            assertEquals<List<ChannelEnding>>(listOf(ChannelEnding.ClosedByPeer), listener.ended)
            assertEquals(0L, client.outstandingReceiveBytes)
            pair.cutWire()
            testScheduler.advanceUntilIdle()
            memory.assertPoolDrained("the side that closed")
        }
}

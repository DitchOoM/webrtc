package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.outcome.Failure
import com.ditchoom.webrtc.dtls.DtlsConfig
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** DTLS that breaks after its handshake is the reason everybody is told, and never a close by the peer, who has said nothing. */
class DtlsBreaksLaterTest {
    /** A record comes in and cannot be opened: the reader, a send afterwards and the state all name DTLS. */
    @Test
    fun aRecordThatCannotBeOpened() =
        sessionTest {
            val net = testNet()
            val counted = LeakTrackingFactory()
            val memory = coroutineContext.held.neverBack(RunsOut(counted)) // counted here
            val alice = session(backgroundScope, net, hostAt(ALICE, 4000), PureKotlinDtls(DtlsConfig(bufferFactory = memory)))
            val bob = session(backgroundScope, net, hostAt(BOB, 5000))
            val channel = TwoPeers(backgroundScope, net, alice, bob).connect()
            val end = async { channel.receiveEach { } }
            testScheduler.runCurrent()
            memory.empty = true
            bob.createDataChannel("brings a record").orFail()

            val ended = assertIs<ChannelEnd.Failed>(withTimeout(TwoPeers.LONG) { end.await() }, "the reader")
            val why = assertIs<PeerConnectionFailureReason.Dtls>(ended.why, "the reader")
            assertEquals<PeerConnectionFailureReason>(why, TwoPeers.failed(alice), "the state")
            assertEquals<Failure>(
                ChannelOver(ChannelEnd.Failed(why)),
                failureOf("a later send: it was our memory") { channel.send("after") },
            )
            alice.close()
            counted.assertPoolDrained("what DTLS had")
            counted.free()
        }

    private class RunsOut(
        private val real: BufferFactory,
    ) : BufferFactory by real {
        var empty = false

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = if (empty) error("no memory is left") else real.allocate(size, byteOrder)
    }
}

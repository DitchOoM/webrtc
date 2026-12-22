package com.ditchoom.webrtc.harness

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A reply that comes after its request was given up is skipped. Read as the answer to the next request, it would shift every later
 * answer by one.
 */
class SignalingCorrelationTest {
    @Test
    fun poll_discards_a_stale_reply_and_returns_the_nonce_matching_records() =
        runTest {
            val signaling = UdpSignaling(StaleThenCorrect(), "sess", BufferFactory.Default)
            assertEquals(listOf("the-offer-sdp"), signaling.poll(Slot.Offer, RecordId(0)))
        }

    /** Answers each GET with an old reply first and then with its own. */
    private class StaleThenCorrect : MailboxSocket {
        private val inbound = Channel<MailboxResponse>(Channel.UNLIMITED)

        override fun send(request: ReadBuffer): Boolean {
            val nonce = GetRequestCodec.decode(request, DecodeContext.Empty).nonce
            inbound.trySend(MailboxResponse(0u, nonce + 4321u, 0u, emptyList()))
            inbound.trySend(MailboxResponse(0u, nonce, 1u, listOf(MailboxRecord("the-offer-sdp"))))
            return true
        }

        override suspend fun receive(): MailboxResponse? = inbound.receiveCatching().getOrNull()

        override fun close() {
            inbound.close()
        }
    }
}

package com.ditchoom.webrtc.harness

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The route to the rendezvous goes away in the middle of the interface-swap lanes. A send that is refused then is a send that was lost:
 * it is tried again at the same pace, and nothing is thrown out of the loop that signals.
 */
class SignalingSendFailureTest {
    /** Refuses every send and has no reply for anybody: a socket that is of no use any more. */
    private class Dead : MailboxSocket {
        var attempts = 0
            private set

        override fun send(request: ReadBuffer): Boolean {
            attempts++
            return false
        }

        override suspend fun receive(): MailboxResponse? = null

        override fun close() = Unit
    }

    private val dead = Dead()
    private val signaling = UdpSignaling(dead, "sess", BufferFactory.Default)

    @Test
    fun a_refused_put_is_tried_again_at_its_pace_and_then_given_up() =
        runTest {
            assertFalse(signaling.put(Slot.Offer, RecordId(0), "the-offer-sdp", timeout = 15.seconds))
            assertEquals(30, dead.attempts, "every 500 ms for 15 s")
            assertEquals(15_000, currentTime)
        }

    @Test
    fun a_refused_poll_has_no_records() =
        runTest {
            assertEquals(emptyList(), signaling.poll(Slot.Answer, RecordId(0)))
        }

    @Test
    fun a_cancelled_put_ends() =
        runTest {
            val put = async { signaling.put(Slot.Offer, RecordId(0), "the-offer-sdp") }
            delay(1_200)
            put.cancelAndJoin()
            assertTrue(put.isCancelled)
            assertEquals(3, dead.attempts)
        }
}

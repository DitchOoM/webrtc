package com.ditchoom.webrtc

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** [sessionTest] sees each kind of thing a session could leave. */
class NothingStaysTest {
    private fun isSeen(
        what: String,
        leave: suspend TestScope.(Held) -> () -> Unit,
    ) = Held().let { held ->
        runTest(held) {
            val takeAway = leave(held)
            val told = assertFailsWith<AssertionError> { held.nothingStays(this) }
            assertTrue(what in told.message.orEmpty(), told.message)
            takeAway()
            held.nothingStays(this)
        }
    }

    @Test
    fun memory() =
        isSeen("1 pieces of the SCTP memory") { held ->
            val buffer = held.memory("SCTP").allocate(16.bytes, ByteOrder.BIG_ENDIAN)
            val part = buffer.slice()
            buffer.freeIfNeeded()
            val free: () -> Unit = { part.freeIfNeeded() }
            free
        }

    @Test
    fun aCoroutine() =
        isSeen("a coroutine of session 1") { held ->
            val waits = launch(held.life(backgroundScope)) { awaitCancellation() }
            val stop: () -> Unit = { waits.cancel() }
            stop
        }

    @Test
    fun anEnd() =
        isSeen("the end") {
            val end = assertIs<EndOpened.Opened>(testNet().enter().open(addressOf("10.0.0.1", 4000), EndFragmentation.Allowed))
            val close: () -> Unit = { end.link.close() }
            close
        }
}

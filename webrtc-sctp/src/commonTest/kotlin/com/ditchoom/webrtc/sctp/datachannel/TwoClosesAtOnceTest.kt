package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.datachannel.UnreadMessages.End.GivenBack
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/** A second close comes while the first one is giving back. The second runs inside the first here, which is the order two threads could have. */
class TwoClosesAtOnceTest {
    private class Beside(
        private val during: Beside.(Int) -> Unit,
    ) {
        val back = ArrayList<Int>()
        val unread: UnreadMessages<Int> = UnreadMessages(::take)

        private fun take(message: Int) {
            during(message)
            back += message
        }
    }

    @Test
    fun whenTheSecondReturnsNothingIsUnread() =
        runTest {
            val beside =
                Beside { message ->
                    if (message == 1) {
                        unread.abandon(GivenBack.Connection)
                        assertEquals(listOf(2, 3), back, "given back when the second close returned")
                        assertTrue(unread.isOver, "a reader could begin with a message")
                    }
                }
            for (i in 1..3) beside.unread.add(i)
            beside.unread.abandon(GivenBack.Channel)
            assertEquals(listOf(2, 3, 1), beside.back)
            assertEquals<UnreadMessages.End>(GivenBack.Channel, beside.unread.each { fail("handed over") }, "the first close ended it")
        }

    /** The second gives back the last message, and the first finds none after its own failed. */
    @Test
    fun whenGivingBackThrowsTheReadingEndsAllTheSame() =
        runTest {
            val beside =
                Beside { message ->
                    if (message == 1) {
                        unread.abandon(GivenBack.Connection)
                        error("cannot be given back")
                    }
                }
            for (i in 1..2) beside.unread.add(i)
            assertFailsWith<IllegalStateException> { beside.unread.abandon(GivenBack.Channel) }
            assertEquals(listOf(2), beside.back)
            assertEquals<UnreadMessages.End>(GivenBack.Channel, beside.unread.each { fail("handed over") })
        }
}

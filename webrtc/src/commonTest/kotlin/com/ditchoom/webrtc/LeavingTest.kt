package com.ditchoom.webrtc

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Three channels hold messages, and somebody closes the connection while the first of them is giving back: from inside that, which no thread does later. */
class LeavingTest {
    private fun besides(
        first: suspend (Leaving, Job) -> Unit,
        second: suspend (Leaving, Job) -> Unit,
    ) = runTest {
        val owner = Job()
        val leaving = Leaving(owner)
        val back = ArrayList<Int>()
        val whenItReturned = ArrayList<List<Int>>()
        val test: TestScope = this
        for (channel in 1..3) {
            leaving.atItsBeginning {
                if (channel == 1) {
                    test.launch(start = CoroutineStart.UNDISPATCHED) {
                        second(leaving, owner)
                        whenItReturned += back.toList()
                    }
                }
                back += channel
            }
        }
        first(leaving, owner)
        assertEquals(listOf(1, 2, 3), back)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(listOf(1, 2, 3)), whenItReturned)
        owner.cancel()
    }

    private val close: suspend (Leaving, Job) -> Unit = { leaving, _ -> leaving.begin() }
    private val endOfTheOwner: suspend (Leaving, Job) -> Unit = { _, owner -> owner.cancelAndJoin() }

    @Test
    fun aSecondCloseWaitsForTheFirst() = besides(close, close)

    @Test
    fun theOwnerWaitsForAClose() = besides(close, endOfTheOwner)

    @Test
    fun aCloseWaitsForTheOwner() = besides(endOfTheOwner, close)
}

package com.ditchoom.webrtc.ice

import kotlin.test.Test
import kotlin.test.assertTrue

class IceTest {
    @Test
    fun failureReasonIsTyped() {
        val reason: IceFailureReason = IceFailureReason.AllPairsFailed(pairsTried = 3)
        assertTrue(reason is IceFailureReason.AllPairsFailed)
    }
}

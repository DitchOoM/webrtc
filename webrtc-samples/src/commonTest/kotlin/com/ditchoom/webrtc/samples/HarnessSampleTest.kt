package com.ditchoom.webrtc.samples

import com.ditchoom.webrtc.testsuite.harness.HarnessSupport
import com.ditchoom.webrtc.testsuite.harness.NatType
import com.ditchoom.webrtc.testsuite.harness.webRtcHarnessSupport
import com.ditchoom.webrtc.testsuite.harness.withWebRtcHarness
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HarnessSampleTest {
    @Test
    fun aMessageGetsThroughTwoNatsAndLoss() =
        runTest {
            val support = webRtcHarnessSupport()
            if (support is HarnessSupport.Unavailable) return@runTest println("skipped: ${support.reason}")
            withWebRtcHarness(scope = backgroundScope) {
                natType(NatType.Symmetric) // both peers behind a symmetric NAT (RFC 4787)
                relayOnly() // through the TURN server
                impaired(loss = 0.05)
                assertEquals("ping", roundTrip("ping"))
                assertNoBufferLeaks() // every buffer the scenario allocated came back
            }
        }
}

package com.ditchoom.webrtc

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Settings that contradict each other are the application's own mistake: [webRtc] says so in its answer, and throws nothing. */
class BadSettingsTest {
    @Test
    fun aPatienceThatIsNegativeIsBadSettings() =
        runTest {
            val support =
                webRtc(backgroundScope) {
                    lostPathPatience = (-1).seconds
                }
            val why = assertIs<WebRtcUnavailable.BadSettings>(assertIs<WebRtcSupport.Unavailable>(support).why)
            assertTrue("lost path" in why.why, why.why)
        }

    @Test
    fun optionsThatDoNotGoTogetherAreBadSettings() =
        runTest {
            val support =
                webRtc(backgroundScope) {
                    ownStack {
                        sctp {
                            sendBufferHighWaterBytes = 1_000
                            sendBufferLowWaterBytes = 2_000
                        }
                    }
                }
            assertIs<WebRtcUnavailable.BadSettings>(assertIs<WebRtcSupport.Unavailable>(support).why)
        }
}

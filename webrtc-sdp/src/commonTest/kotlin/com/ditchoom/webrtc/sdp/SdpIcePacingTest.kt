package com.ditchoom.webrtc.sdp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** `a=ice-pacing` (RFC 8839 section 5.5): of the whole session, in milliseconds, and 50 when it is not said. */
class SdpIcePacingTest {
    private fun written(pacing: Duration): String =
        dataChannelDescription(
            DataChannelParameters(
                "ufrag",
                "0123456789abcdef0123456789abcdef",
                Fingerprint("sha-256", "AA:BB"),
                SetupRole.ActPass,
                icePacing = pacing,
            ),
            sessionId = "1",
            sessionVersion = 1,
        ).toText()

    private fun read(sdp: String): Duration = assertIs<SdpParseResult.Success>(SessionDescription.parseText(sdp)).description.icePacing()

    @Test
    fun whatIsWrittenIsReadBeforeTheFirstSection() {
        val sdp = written(20.milliseconds)
        assertEquals(
            "a=ice-pacing:20",
            sdp
                .substringBefore("m=")
                .lines()
                .single { "pacing" in it }
                .trim(),
        )
        assertEquals(20.milliseconds, read(sdp))
    }

    @Test
    fun theDefaultIsNotWrittenAndAnAbsentOneMeansIt() {
        val sdp = written(50.milliseconds)
        assertEquals(false, "ice-pacing" in sdp)
        assertEquals(50.milliseconds, read(sdp))
    }

    @Test
    fun aValueThatIsNoNumberSaysNothing() {
        val sdp = written(20.milliseconds)
        for (bad in listOf("", "-1", "+5", "1.5", "20 ", "20ms", "12345678901", "\u0665")) {
            assertEquals(50.milliseconds, read(sdp.replace("ice-pacing:20", "ice-pacing:$bad")), "'$bad'")
        }
        assertEquals(9_999_999_999.milliseconds, read(sdp.replace("ice-pacing:20", "ice-pacing:9999999999")))
        assertEquals(0.milliseconds, read(sdp.replace("ice-pacing:20", "ice-pacing:0")))
    }
}

package com.ditchoom.webrtc

import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.getOrElse
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The path is gone for a while and comes back by itself, before consent has expired. SCTP has doubled its timer meanwhile: on a phone that was
 * without Wi-Fi for 20 seconds the channel was silent for 31. The next check that is answered, one every 4 to 6 seconds, says that the path is back.
 */
class PathAnswersAgainTest {
    /** How long nothing arrives when the path is gone for [away] milliseconds. Ten messages a second go each way all the time. */
    private fun silence(away: Long): Long {
        var longest = 0L
        sessionTest {
            val net = testNet()
            val p = TwoPeers(backgroundScope, net)
            val chat = p.connect()
            var last = currentTime
            val got = ArrayList<Int>()
            backgroundScope.launch {
                chat.receiveEach {
                    longest = maxOf(longest, currentTime - last)
                    last = currentTime
                    got += it.contentAsString().trim().toInt()
                }
            }
            backgroundScope.launch {
                var n = 0
                while (true) {
                    // small ones would go beside the oldest, in what is left of the window
                    chat.send("${n++}".padEnd(100)).getOrElse { return@launch }
                    delay(100)
                }
            }
            delay(3_000)
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> true }
            delay(away)
            net.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
            delay(40_000)
            assertEquals(got.indices.toList(), got, "each one, once and in order")
        }
        return longest
    }

    @Test
    fun theOldestMessageGoesWithTheFirstAnsweredCheck() {
        // Consent expires 30 seconds after the last answer, which can be 6 seconds old when the path goes, and the next check comes up to 6 after
        // the path is back: beyond 18 seconds it is a matter of luck.
        for (away in listOf(8_000L, 12_000L, 16_000L, 17_500L)) {
            val silence = silence(away)
            assertTrue(silence <= away + LONGEST_BETWEEN_CHECKS + 300, "away for $away ms, silent for $silence ms")
        }
    }

    private companion object {
        /** RFC 7675 section 5.1: 5 seconds, times 0.8 to 1.2. */
        const val LONGEST_BETWEEN_CHECKS = 6_000L
    }
}

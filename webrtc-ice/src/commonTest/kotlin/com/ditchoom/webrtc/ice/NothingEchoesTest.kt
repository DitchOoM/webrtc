package com.ditchoom.webrtc.ice

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What arrives makes us answer, and an answer or a check it triggers must not bring the next one for ever. Every message arrives more than once here and
 * out of order, both sides may begin in the same role, and what they say has a bound.
 */
class NothingEchoesTest {
    @Test
    fun checksTheirAnswersAndConsent() {
        for (candidates in listOf(1, 3)) {
            for (copies in listOf(1, 2, 4)) {
                for (sameRole in listOf(false, true)) {
                    var silent = false
                    var messages = 0
                    val two =
                        TwoAgents(20.milliseconds, bobIs = if (sameRole) IceRole.Controlling else IceRole.Controlled) { _, _ -> !silent }
                    two.watches = { _, _, _ -> check(++messages < 2_000) { "no end: $copies copies, same role: $sameRole" } }
                    two.copies = { number -> (0 until copies).map { (it * (7 + number % 5) * 6).milliseconds } }
                    val a = (1..candidates).map { IceCandidate.host(literal("10.0.0.$it", 4000)) }
                    val b = (1..candidates).map { IceCandidate.host(literal("10.0.1.$it", 5000)) }
                    two.signal(a, b)
                    assertTrue(two.run(10.seconds) { two.alice.isConnected && two.bob.isConnected })
                    two.run(5.seconds) { false }
                    // For a pair: a check of each side, the one each triggers, one for the role; and an answer to every copy.
                    val settling = messages
                    val pairs = candidates * candidates
                    assertTrue(
                        settling <= pairs * 5 * (1 + copies),
                        "$settling messages for $pairs pairs, $copies copies, same role: $sameRole",
                    )
                    two.run(1.minutes) { false }
                    assertTrue(messages - settling <= CONSENT_A_MINUTE * (1 + copies), "${messages - settling} in a minute, $copies copies")
                    silent = true
                    two.run(10.seconds) { false }
                    silent = false
                    val before = messages
                    two.run(1.minutes) { false }
                    assertTrue(messages - before <= CONSENT_A_MINUTE * (1 + copies), "${messages - before} after a silence, $copies copies")
                    two.close()
                }
            }
        }
    }

    private companion object {
        /** Of both sides together, at least four seconds apart (RFC 7675 section 5.1), and the first ones. */
        const val CONSENT_A_MINUTE = 32
    }
}

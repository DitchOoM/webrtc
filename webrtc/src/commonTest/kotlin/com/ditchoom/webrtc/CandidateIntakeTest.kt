@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class, ExperimentalDatagramApi::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.webrtc.ice.DatagramBinder
import com.ditchoom.webrtc.ice.MdnsResolver
import com.ditchoom.webrtc.sdp.SdpType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** How many of the peer's candidates a session works on at a time, before and after its transport exists. */
class CandidateIntakeTest {
    @Test
    fun at_most_a_hundred_names_are_looked_up_at_once_and_the_others_are_reported() = intake(afterDescription = true)

    @Test
    fun at_most_a_hundred_candidates_wait_for_the_transport() = intake(afterDescription = false)

    private fun intake(afterDescription: Boolean) =
        runTest {
            val net = TestNet()
            var lookups = 0
            val clock: () -> Instant = { Instant.fromEpochSeconds(0) + testScheduler.currentTime.milliseconds }

            fun peer(
                seed: Int,
                ip: String,
            ) = NativePeerConnection(
                scope = backgroundScope,
                clock = clock,
                random = Random(seed),
                binder = DatagramBinder { net.bind(it) },
                gathering = { it.gatherHost(ip, 4000) },
                dtls = PlaintextDtls,
                config =
                    PeerConnectionConfig(
                        mdnsResolver =
                            MdnsResolver {
                                lookups++
                                awaitCancellation()
                            },
                    ),
            )
            val alice = peer(1, "10.0.0.1")
            val bob = peer(2, "10.0.0.2")
            var reported = 0
            backgroundScope.launch { bob.diagnostics.collect { if (it is SessionDiagnostic.RemoteCandidateDiscarded) reported++ } }
            val offer = alice.createOffer()

            suspend fun trickle() {
                for (i in 0 until 500) {
                    val name = i.toString().padStart(8, '0') + "-0000-4000-8000-000000000000.local"
                    bob.addIceCandidate("candidate:$i 1 udp 2130706431 $name 5000 typ host")
                    runCurrent()
                }
            }
            if (!afterDescription) trickle()
            bob.setRemoteDescription(SdpType.Offer, offer)
            bob.setLocalDescription(SdpType.Answer, bob.createAnswer())
            if (afterDescription) trickle()
            runCurrent()
            assertEquals(100, lookups)
            // Before a description there is no generation to name in a report.
            assertEquals(if (afterDescription) 400 else 0, reported)
        }
}

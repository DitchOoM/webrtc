@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.SignatureSupport
import com.ditchoom.buffer.crypto.signatures
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.ice.IceDataReadResult
import com.ditchoom.webrtc.ice.IceDataTransport
import com.ditchoom.webrtc.sdp.Fingerprint
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** The DTLS pump runs in the application's scope, so a failure inside it has to reach the session and nothing else. */
class DtlsPumpFailureTest {
    @Test
    fun a_throw_inside_the_pump_is_a_typed_failure_and_never_reaches_the_scope() =
        runTest {
            if (CryptoCapabilities.signatures(SignatureScheme.EcdsaP256) !is SignatureSupport.Blocking) return@runTest
            val escaped = mutableListOf<Throwable>()
            val application =
                CoroutineScope(
                    SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, e -> escaped += e },
                )
            var reads = 0
            val clock: () -> Instant = {
                check(reads++ < 1) { "clock broke" }
                Instant.fromEpochSeconds(0)
            }
            val silentPeer =
                object : IceDataTransport {
                    override suspend fun send(packet: ReadBuffer) = Unit

                    override suspend fun receive(): IceDataReadResult = awaitCancellation()

                    override fun close() = Unit
                }
            val anyDigest = Fingerprint("sha-256", List(32) { "AA" }.joinToString(":"))
            val thrown =
                assertFailsWith<WebRtcException> { PureKotlinDtls(application, clock).secure(silentPeer, DtlsRole.Client, anyDigest) }
            testScheduler.advanceUntilIdle()
            application.cancel()

            assertEquals(emptyList(), escaped.map { it.message })
            assertIs<DtlsFailureReason.Internal>(assertIs<PeerConnectionFailureReason.Dtls>(thrown.failure).reason)
        }
}

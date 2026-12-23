package com.ditchoom.webrtc.testsuite.harness

import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.SignatureSupport
import com.ditchoom.buffer.crypto.signatures

/**
 * Whether this platform can run a [withWebRtcHarness] scenario. The scenario runs the real session engine, which needs blocking
 * ECDSA-P256 signatures from the platform's crypto; browsers, and js and wasm under Node today, only have asynchronous ones.
 *
 * Ask before the scenario, so that a common test does not turn red on a platform that cannot run it, and skips itself visibly:
 *
 * ```kotlin
 * @Test fun relayOnly() = runTest {
 *     val support = webRtcHarnessSupport()
 *     if (support is HarnessSupport.Unavailable) return@runTest println("skipped: ${support.reason}")
 *     withWebRtcHarness(scope = backgroundScope) { relayOnly(); establish() }
 * }
 * ```
 *
 * [withWebRtcHarness] called anyway fails with a [WebRtcHarnessUnavailableException] that carries the same reason.
 */
public sealed interface HarnessSupport {
    /** A scenario runs here. */
    public data object Available : HarnessSupport

    /** No scenario runs here, for [reason]. */
    public class Unavailable(
        public val reason: HarnessUnavailableReason,
    ) : HarnessSupport {
        override fun equals(other: Any?): Boolean = other is Unavailable && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Unavailable(reason=$reason)"
    }
}

/** Why a platform cannot run a scenario. */
public sealed interface HarnessUnavailableReason {
    /** The platform's crypto has no blocking ECDSA-P256 signatures, which the session engine needs. */
    public data object NoBlockingSignatures : HarnessUnavailableReason
}

/** A [withWebRtcHarness] scenario was started on a platform that cannot run it. */
public class WebRtcHarnessUnavailableException(
    public val reason: HarnessUnavailableReason,
) : IllegalStateException("the WebRTC harness cannot run on this platform: $reason")

/** Whether this platform can run a scenario; see [HarnessSupport]. */
public fun webRtcHarnessSupport(): HarnessSupport =
    if (CryptoCapabilities.signatures(SignatureScheme.EcdsaP256) is SignatureSupport.Blocking) {
        HarnessSupport.Available
    } else {
        HarnessSupport.Unavailable(HarnessUnavailableReason.NoBlockingSignatures)
    }

package com.ditchoom.webrtc.dtls

import kotlin.coroutines.cancellation.CancellationException

/**
 * The last resort around code that handles bytes from the network: whatever it throws becomes a value of [F] by [toFailure],
 * so no input can throw into the caller. Cancellation is not a failure and passes through.
 */
internal class FailureGuard<out F>(
    val toFailure: (Throwable) -> F,
) {
    inline fun <R> run(
        onFailure: (F) -> R,
        block: () -> R,
    ): R =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            onFailure(toFailure(e))
        }
}

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.webrtc.dtls.DtlsException
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange

/**
 * The shared secret with [peerPoint], which is whatever the peer sent: a point of the wrong size, off the curve or of low
 * order is refused. A [DtlsException] is about this platform and not about the point, so it passes through.
 */
internal fun EcdheKeyExchange.agree(peerPoint: ReadBuffer): Check<PlatformBuffer> =
    try {
        Check.Passed(premasterSecret(peerPoint))
    } catch (e: DtlsException) {
        throw e
    } catch (_: Exception) {
        Check.Refused
    }

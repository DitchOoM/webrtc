package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsException
import com.ditchoom.webrtc.stun.EntropyRandom

/**
 * How a session speaks DTLS. These are settings: any number of connections may share them, and each makes a certificate of its own, whose
 * `a=fingerprint` is in its descriptions.
 *
 * The engine is pure Kotlin and runs on every target but the browsers, which bring their own.
 */
public class PureKotlinDtls(
    internal val config: DtlsConfig = DtlsConfig(random = EntropyRandom()),
) {
    /** A new certificate and the engine for one association. */
    internal fun newEngine(): DtlsEngine =
        try {
            DtlsEngine(config)
        } catch (e: DtlsException) {
            throw WebRtcException(PeerConnectionFailureReason.Dtls(e.reason), e)
        }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsCertificate
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsException
import com.ditchoom.webrtc.stun.EntropyRandom

/**
 * How a session speaks DTLS. These are settings: any number of connections may share them, and each makes a certificate of its own, whose
 * `a=fingerprint` is in its descriptions.
 *
 * The engine is pure Kotlin and runs on every target but the browsers, which bring their own.
 */
@InternalWebRtcApi
public class PureKotlinDtls(
    internal val config: DtlsConfig = DtlsConfig(random = EntropyRandom()),
) {
    /** The certificate of one connection. */
    internal fun newCertificate(): DtlsCertificate =
        try {
            DtlsCertificate(config)
        } catch (e: DtlsException) {
            throw WebRtcException(PeerConnectionFailureReason.Dtls(e.reason).kind(), e)
        }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsException
import com.ditchoom.webrtc.sdp.Fingerprint
import com.ditchoom.webrtc.stun.EntropyRandom

/**
 * A session's DTLS identity: the certificate it presents and the settings of its handshake. The certificate is made with this
 * object, because its fingerprint goes into the offer before anything is sent. One identity serves one [NativePeerConnection].
 *
 * The engine is pure Kotlin and runs on every target but the browsers, which bring their own.
 */
public class PureKotlinDtls(
    internal val config: DtlsConfig = DtlsConfig(random = EntropyRandom()),
) {
    private val engine: DtlsEngine =
        try {
            DtlsEngine(config)
        } catch (e: DtlsException) {
            throw WebRtcException(PeerConnectionFailureReason.Dtls(e.reason), e)
        }

    private var taken = false

    /** The `a=fingerprint` (RFC 8122) of the certificate this identity presents. */
    public val localFingerprint: Fingerprint = Fingerprint("sha-256", engine.localFingerprint.sdpValue)

    /** The engine, for the one session that uses this identity. */
    internal fun take(): DtlsEngine {
        check(!taken) { "a PureKotlinDtls is one session's identity: make one for each NativePeerConnection" }
        taken = true
        return engine
    }
}

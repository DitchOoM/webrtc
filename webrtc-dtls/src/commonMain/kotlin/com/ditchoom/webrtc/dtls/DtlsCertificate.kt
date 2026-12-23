package com.ditchoom.webrtc.dtls

import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate

/**
 * A self-signed certificate and its key, for more than one [DtlsEngine], one after the other: a handshake that has to begin again gets an
 * engine of its own, and the fingerprint the peer has been told stays true. An engine this is lent to does not close it.
 */
@InternalDtlsApi
public class DtlsCertificate(
    config: DtlsConfig,
) : AutoCloseable {
    internal val selfSigned = SelfSignedCertificate.generate(config.bufferFactory, config.random)

    /** What goes into `a=fingerprint`. */
    public val fingerprint: CertificateFingerprint = selfSigned.fingerprint

    /** Frees the key. Call once, when every engine it was lent to is closed. */
    override fun close(): Unit = selfSigned.close()
}

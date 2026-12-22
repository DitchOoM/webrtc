package com.ditchoom.webrtc.dtls

/** Whose certificate a handshake takes: the peer's fingerprints come with its description (RFC 8122), which may be on its way still. */
@InternalDtlsApi
public sealed interface ExpectedPeer {
    /** Every certificate is taken, and the fingerprint is compared when it is known. */
    @InternalDtlsApi
    public data object NotKnownYet : ExpectedPeer

    /** One with a fingerprint among [fingerprints]. */
    @InternalDtlsApi
    public class OneOf(
        public val fingerprints: Set<CertificateFingerprint>,
    ) : ExpectedPeer

    @InternalDtlsApi
    public fun admits(fingerprint: CertificateFingerprint): Boolean =
        when (this) {
            NotKnownYet -> true
            is OneOf -> fingerprint in fingerprints
        }
}

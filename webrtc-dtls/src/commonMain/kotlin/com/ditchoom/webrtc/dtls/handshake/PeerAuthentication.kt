package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.EcdsaSignatureEncoding
import com.ditchoom.buffer.crypto.KeyAgreementCurve
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.SignatureSupport
import com.ditchoom.buffer.crypto.VerifyKey
import com.ditchoom.buffer.crypto.constantTimeEquals
import com.ditchoom.buffer.crypto.ecdsaSignatureEncoding
import com.ditchoom.buffer.crypto.ecdsaSignatureToP1363
import com.ditchoom.buffer.crypto.signatures
import com.ditchoom.buffer.crypto.spkiToEcPublicKey
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.CertificateFingerprint
import com.ditchoom.webrtc.dtls.crypto.DerReader
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.wire.SignatureSchemeId

/** The outcome of a check a peer has to pass. */
internal sealed interface Check<out T> {
    class Passed<T>(
        val value: T,
    ) : Check<T>

    data object Refused : Check<Nothing>
}

/*
 * The three things a peer has to show, as three types. Each can only be built from the one before it, so a session can only
 * report the fingerprint of a certificate whose key signed this handshake and whose owner finished it.
 */

/** A certificate the peer sent. It says nothing about the peer until its key signs the handshake. */
internal class ReceivedCertificate private constructor(
    val key: VerifyKey,
    val fingerprint: CertificateFingerprint,
) {
    companion object {
        /** Refused when [der] does not carry a P-256 key, the only kind this stack verifies. */
        fun of(
            der: ReadBuffer,
            factory: BufferFactory,
        ): Check<ReceivedCertificate> {
            val spki = DerReader.extractSpki(der, factory) ?: return Check.Refused
            val point =
                try {
                    spkiToEcPublicKey(KeyAgreementCurve.P256, spki, factory)
                } catch (_: Exception) {
                    return Check.Refused
                } finally {
                    spki.freeIfNeeded()
                }
            return try {
                // `ecdsaP256` copies the point, so nothing here refers to [der] afterwards.
                Check.Passed(ReceivedCertificate(VerifyKey.ecdsaP256(point), SelfSignedCertificate.fingerprintOf(der, factory)))
            } finally {
                point.freeIfNeeded()
            }
        }
    }
}

/** A certificate whose private key signed this handshake. */
internal class ProvenCertificate private constructor(
    val fingerprint: CertificateFingerprint,
) {
    companion object {
        fun verify(
            certificate: ReceivedCertificate,
            signed: ReadBuffer,
            scheme: SignatureSchemeId,
            signature: ReadBuffer,
            factory: BufferFactory,
        ): Check<ProvenCertificate> {
            if (scheme != SignatureSchemeId.EcdsaSecp256r1Sha256) return Check.Refused
            val valid =
                try {
                    verifyDer(certificate.key, signed, signature, factory)
                } catch (_: Exception) {
                    false
                }
            return if (valid) Check.Passed(ProvenCertificate(certificate.fingerprint)) else Check.Refused
        }

        private fun verifyDer(
            key: VerifyKey,
            signed: ReadBuffer,
            signature: ReadBuffer,
            factory: BufferFactory,
        ): Boolean {
            val ops = blockingSignatures().ops
            if (ecdsaSignatureEncoding == EcdsaSignatureEncoding.Der) return ops.verifyBlocking(key, signed, signature)
            val converted = ecdsaSignatureToP1363(SignatureScheme.EcdsaP256, signature, factory)
            return try {
                ops.verifyBlocking(key, signed, converted)
            } finally {
                converted.freeIfNeeded()
            }
        }
    }
}

/** The peer that owns the proven certificate and saw the same handshake: the only thing a session is established with. */
internal class AuthenticatedPeer private constructor(
    val fingerprint: CertificateFingerprint,
) {
    companion object {
        fun confirm(
            certificate: ProvenCertificate,
            expectedVerifyData: ReadBuffer,
            receivedVerifyData: ReadBuffer,
        ): Check<AuthenticatedPeer> =
            if (expectedVerifyData.constantTimeEquals(receivedVerifyData)) {
                Check.Passed(AuthenticatedPeer(certificate.fingerprint))
            } else {
                Check.Refused
            }
    }
}

internal fun blockingSignatures(): SignatureSupport.Blocking {
    val support = CryptoCapabilities.signatures(SignatureScheme.EcdsaP256)
    check(support is SignatureSupport.Blocking) { "ECDSA-P256 blocking signatures unavailable on this target" }
    return support
}

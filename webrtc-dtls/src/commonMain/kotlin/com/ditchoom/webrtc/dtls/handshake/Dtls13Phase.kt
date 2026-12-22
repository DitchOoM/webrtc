package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.KeyExchangeGroup
import com.ditchoom.webrtc.dtls.crypto.Dtls13RecordProtection
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange

/**
 * Where a DTLS 1.3 handshake stands. A phase holds exactly what exists at that point and names the one message that may come
 * next, so a message out of order has no phase that takes it. [Established] needs an [AuthenticatedPeer].
 */
internal sealed interface Dtls13Phase {
    /** Free what this phase owns. Called once, when the handshake ends; a transition hands the material on instead. */
    fun release() = Unit

    data object NotStarted : Dtls13Phase

    // ── client ──

    /** Our ClientHello is out: a ServerHello, or one HelloRetryRequest while [retry] allows it. */
    class AwaitServerHello(
        val offer: KeyOffer,
        val retry: RetryAllowance,
    ) : Dtls13Phase {
        override fun release() = offer.release()
    }

    class AwaitEncryptedExtensions(
        val keys: HandshakeKeys,
    ) : Dtls13Phase {
        override fun release() = keys.release()
    }

    /** RFC 8827 authenticates both sides, so the server has to ask for our certificate. */
    class AwaitCertificateRequest(
        val keys: HandshakeKeys,
    ) : Dtls13Phase {
        override fun release() = keys.release()
    }

    class AuthenticatingServer(
        val keys: HandshakeKeys,
        val proof: PeerProof,
    ) : Dtls13Phase {
        override fun release() = keys.release()
    }

    // ── server ──

    data object AwaitClientHello : Dtls13Phase

    /** We sent a HelloRetryRequest: the next ClientHello has to bring a share for [group]. */
    class AwaitRetriedClientHello(
        val group: KeyExchangeGroup,
    ) : Dtls13Phase

    class AuthenticatingClient(
        val keys: HandshakeKeys,
        val application: ApplicationKeys,
        val proof: PeerProof,
    ) : Dtls13Phase {
        override fun release() {
            application.release()
            keys.release()
        }
    }

    // ── both ──

    /** [keys] stay for the last flight, which is sent again when the peer shows that it lost it. */
    class Established(
        val peer: AuthenticatedPeer,
        val keys: HandshakeKeys,
        val application: ApplicationKeys,
        val state: DtlsState.Established,
    ) : Dtls13Phase {
        override fun release() {
            application.release()
            keys.release()
        }
    }

    /** Terminal: [state] is Failed or Closed, and every key is gone. */
    class Ended(
        val state: DtlsState,
    ) : Dtls13Phase
}

/** What the peer still has to show, in the one order RFC 8446 section 4.4 allows. */
internal sealed interface PeerProof {
    data object AwaitCertificate : PeerProof

    class AwaitCertificateVerify(
        val certificate: ReceivedCertificate,
    ) : PeerProof

    class AwaitFinished(
        val certificate: ProvenCertificate,
    ) : PeerProof
}

/** RFC 8446 section 4.1.4: at most one HelloRetryRequest per handshake. */
internal enum class RetryAllowance { OneLeft, Used }

/** The group we sent a share for, and the key behind it. */
internal class KeyOffer(
    val group: KeyExchangeGroup,
    val ecdhe: EcdheKeyExchange,
) {
    fun release() = ecdhe.close()
}

/** Epoch 2. [master] stays to derive the application secrets, the two traffic secrets for the Finished values. */
internal class HandshakeKeys(
    val master: ReadBuffer,
    val clientSecret: ReadBuffer,
    val serverSecret: ReadBuffer,
    val protection: Dtls13RecordProtection,
) {
    fun release() {
        protection.close()
        master.freeIfNeeded()
        clientSecret.freeIfNeeded()
        serverSecret.freeIfNeeded()
    }
}

/** Epoch 3, and the RFC 8446 section 7.5 exporter secret. */
internal class ApplicationKeys(
    val protection: Dtls13RecordProtection,
    val exporterMaster: ReadBuffer,
) {
    fun release() {
        protection.close()
        exporterMaster.freeIfNeeded()
    }
}

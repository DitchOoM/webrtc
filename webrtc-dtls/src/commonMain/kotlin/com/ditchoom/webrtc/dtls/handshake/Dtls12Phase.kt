package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.crypto.Dtls12RecordProtection

/**
 * Where a DTLS 1.2 handshake stands. A phase holds exactly what exists at that point and names the one message that may come
 * next, so a message out of order has no phase that takes it. [Established] needs an [AuthenticatedPeer].
 */
internal sealed interface Dtls12Phase {
    /** Free what this phase owns. Called once, when the handshake ends; a transition hands the material on instead. */
    fun release() = Unit

    data object NotStarted : Dtls12Phase

    // ── client: ServerHello, Certificate, ServerKeyExchange, CertificateRequest, ServerHelloDone, Finished ──

    data object AwaitServerHello : Dtls12Phase

    class AwaitServerCertificate(
        val hellos: Hellos,
    ) : Dtls12Phase {
        override fun release() = hellos.release()
    }

    class AwaitServerKeyExchange(
        val hellos: Hellos,
        val certificate: ReceivedCertificate,
    ) : Dtls12Phase {
        override fun release() = hellos.release()
    }

    /** RFC 8827 authenticates both sides, so the server has to ask for our certificate. */
    class AwaitCertificateRequest(
        val hellos: Hellos,
        val certificate: ProvenCertificate,
        val premaster: PlatformBuffer,
    ) : Dtls12Phase {
        override fun release() {
            premaster.freeNativeMemory()
            hellos.release()
        }
    }

    class AwaitServerHelloDone(
        val hellos: Hellos,
        val certificate: ProvenCertificate,
        val premaster: PlatformBuffer,
    ) : Dtls12Phase {
        override fun release() {
            premaster.freeNativeMemory()
            hellos.release()
        }
    }

    // ── server: ClientHello, Certificate, ClientKeyExchange, CertificateVerify, Finished ──

    data object AwaitClientHello : Dtls12Phase

    class AwaitClientCertificate(
        val hellos: Hellos,
    ) : Dtls12Phase {
        override fun release() = hellos.release()
    }

    class AwaitClientKeyExchange(
        val hellos: Hellos,
        val certificate: ReceivedCertificate,
    ) : Dtls12Phase {
        override fun release() = hellos.release()
    }

    class AwaitCertificateVerify(
        val keys: SessionKeys,
        val certificate: ReceivedCertificate,
    ) : Dtls12Phase {
        override fun release() = keys.release()
    }

    // ── both ──

    class AwaitFinished(
        val keys: SessionKeys,
        val certificate: ProvenCertificate,
    ) : Dtls12Phase {
        override fun release() = keys.release()
    }

    class Established(
        val peer: AuthenticatedPeer,
        val keys: SessionKeys,
        val state: DtlsState.Established,
    ) : Dtls12Phase {
        override fun release() = keys.release()
    }

    /** Terminal: [state] is Failed or Closed, and every key is gone. */
    class Ended(
        val state: DtlsState,
    ) : Dtls12Phase
}

/** What the two hellos settled. [peerRandom] is this value's own copy. */
internal class Hellos(
    val peerRandom: ReadBuffer,
    val masterSecret: MasterSecretKind,
) {
    fun release() = peerRandom.freeIfNeeded()
}

/** How the master secret is derived: with the RFC 7627 session hash when both hellos carry the extension. */
internal enum class MasterSecretKind { Extended, Classic }

/** The master secret and the record keys derived from it (epoch 1). */
internal class SessionKeys(
    val hellos: Hellos,
    val master: ReadBuffer,
    val protection: Dtls12RecordProtection,
) {
    fun release() {
        protection.close()
        master.freeIfNeeded()
        hellos.release()
    }
}

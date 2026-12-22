package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.crypto.Dtls12RecordProtection
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DeliveryOrder
import com.ditchoom.webrtc.dtls.wire.HandshakeReassembler
import com.ditchoom.webrtc.dtls.wire.NamedGroup
import com.ditchoom.webrtc.dtls.wire.copyOf

/** Where a DTLS 1.2 handshake stands. [Established] needs an [AuthenticatedPeer]. */
internal sealed interface Dtls12Phase {
    data object NotStarted : Dtls12Phase

    /** The part in clear text, which is all but the last message of each side. */
    class InClearText(
        val candidates: Candidates<Dtls12Step, Flight12>,
    ) : Dtls12Phase

    /** The peer has proven what it said, and only its Finished is missing. */
    class AwaitFinished(
        val settled: Settled12,
        val certificate: ProvenCertificate,
    ) : Dtls12Phase

    class Established(
        val settled: Settled12,
        val state: DtlsState.Established,
    ) : Dtls12Phase

    /** Terminal: [state] is Failed or Closed, and every key is gone. */
    class Ended(
        val state: DtlsState,
    ) : Dtls12Phase
}

/**
 * What a candidate waits for. A step holds exactly what exists at that point and names the one message that may come next, so a message out of
 * order has no step that takes it.
 */
internal sealed interface Dtls12Step : CandidateStep {
    // ── client: ServerHello, Certificate, ServerKeyExchange, CertificateRequest, ServerHelloDone, Finished ──

    data object AwaitServerHello : Dtls12Step

    class AwaitServerCertificate(
        val hellos: Hellos,
    ) : Dtls12Step {
        override fun release() = hellos.release()
    }

    class AwaitServerKeyExchange(
        val hellos: Hellos,
        val certificate: ReceivedCertificate,
    ) : Dtls12Step {
        override fun release() = hellos.release()
    }

    /** RFC 8827 authenticates both sides, so the server has to ask for our certificate. */
    class AwaitCertificateRequest(
        val exchange: ServerExchange,
    ) : Dtls12Step {
        override fun release() = exchange.release()
    }

    class AwaitServerHelloDone(
        val exchange: ServerExchange,
    ) : Dtls12Step {
        override fun release() = exchange.release()
    }

    /** Our Finished is sent. The server's is the first thing that proves what it said. */
    class AwaitServerFinished(
        val keys: SessionKeys,
        val certificate: ProvenCertificate,
    ) : Dtls12Step {
        override fun release() = keys.release()
    }

    // ── server: ClientHello, Certificate, ClientKeyExchange, CertificateVerify; that one proves all of them ──

    data object AwaitClientHello : Dtls12Step

    class AwaitClientCertificate(
        val hellos: Hellos,
    ) : Dtls12Step {
        override fun release() = hellos.release()
    }

    class AwaitClientKeyExchange(
        val hellos: Hellos,
        val certificate: ReceivedCertificate,
    ) : Dtls12Step {
        override fun release() = hellos.release()
    }

    class AwaitCertificateVerify(
        val keys: SessionKeys,
        val certificate: ReceivedCertificate,
    ) : Dtls12Step {
        override fun release() = keys.release()
    }
}

/** One record of a flight, kept for retransmission; [payload] is the flight's to free. */
internal sealed interface FlightItem12 {
    val payload: ReadBuffer

    class Plain(
        val contentType: ContentType,
        override val payload: ReadBuffer,
    ) : FlightItem12

    class Protected(
        override val payload: ReadBuffer,
        val protection: Dtls12RecordProtection,
    ) : FlightItem12
}

/** What one side says in one go, and says again until it is answered. */
internal class Flight12(
    val items: List<FlightItem12>,
) {
    fun release() {
        for (item in items) item.payload.freeIfNeeded()
    }
}

/** The one way the handshake went, once the peer has proven what it said. */
internal class Settled12(
    val conversation: Conversation,
    val keys: SessionKeys,
    var flight: Flight12,
    factory: BufferFactory,
) {
    /** What comes protected from here on; a number below its first was taken in clear text. */
    val messages = HandshakeReassembler(factory, DeliveryOrder.InSequence(conversation.peerNumber))

    fun release() {
        messages.close()
        conversation.close()
        keys.release()
    }
}

/** What the two hellos settled. [peerRandom] is this value's own copy. */
internal class Hellos(
    val peerRandom: ReadBuffer,
    val masterSecret: MasterSecretKind,
) {
    fun fork(factory: BufferFactory) = Hellos(copyOf(peerRandom, factory), masterSecret)

    fun release() = peerRandom.freeIfNeeded()
}

/** What the client has after the ServerKeyExchange. [serverPoint] is this value's own copy. */
internal class ServerExchange(
    val hellos: Hellos,
    val certificate: ProvenCertificate,
    val group: NamedGroup,
    val serverPoint: ReadBuffer,
) {
    fun fork(factory: BufferFactory) = ServerExchange(hellos.fork(factory), certificate, group, copyOf(serverPoint, factory))

    fun release() {
        serverPoint.freeIfNeeded()
        hellos.release()
    }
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

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.KeyExchangeGroup
import com.ditchoom.webrtc.dtls.crypto.Dtls13RecordProtection
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange
import com.ditchoom.webrtc.dtls.wire.DeliveryOrder
import com.ditchoom.webrtc.dtls.wire.HandshakeReassembler

/** Where a DTLS 1.3 handshake stands. [Established] needs an [AuthenticatedPeer]. */
internal sealed interface Dtls13Phase {
    data object NotStarted : Dtls13Phase

    /** The hellos, and after them until the first protected record of the peer opens. */
    class InClearText(
        val candidates: Candidates<Dtls13Step, Flight13>,
    ) : Dtls13Phase

    /** The peer has proven the hellos. A phase of this kind names the one message that may come next. */
    sealed interface Protected : Dtls13Phase {
        val settled: Settled13
    }

    class AwaitEncryptedExtensions(
        override val settled: Settled13,
    ) : Protected

    /** RFC 8827 authenticates both sides, so the server has to ask for our certificate. */
    class AwaitCertificateRequest(
        override val settled: Settled13,
    ) : Protected

    class AuthenticatingServer(
        override val settled: Settled13,
        val proof: PeerProof,
    ) : Protected

    class AuthenticatingClient(
        override val settled: Settled13,
        val application: ApplicationKeys,
        val proof: PeerProof,
    ) : Protected

    /** The handshake keys stay for the last flight, which is sent again when the peer shows that it lost it. */
    class Established(
        override val settled: Settled13,
        val application: ApplicationKeys,
        val state: DtlsState.Established,
    ) : Protected

    /** Terminal: [state] is Failed or Closed, and every key is gone. */
    class Ended(
        val state: DtlsState,
    ) : Dtls13Phase
}

/** What a candidate waits for, with exactly what exists at that point. */
internal sealed interface Dtls13Step : CandidateStep {
    /** Our ClientHello is out: a ServerHello, or one HelloRetryRequest while [retry] allows it. */
    class AwaitServerHello(
        val offer: KeyOffer,
        val retry: RetryAllowance,
    ) : Dtls13Step {
        override fun release() = offer.release()
    }

    data object AwaitClientHello : Dtls13Step

    /** We sent a HelloRetryRequest: the next ClientHello has to bring a share for [group]. */
    class AwaitRetriedClientHello(
        val group: KeyExchangeGroup,
    ) : Dtls13Step

    /** The hellos are said, and the peer's next record is protected: the keys that open it prove them. */
    sealed interface Keyed : Dtls13Step {
        val keys: HandshakeKeys
    }

    class AwaitServerFlight(
        override val keys: HandshakeKeys,
    ) : Keyed {
        override fun release() = keys.release()
    }

    class AwaitClientFlight(
        override val keys: HandshakeKeys,
        val application: ApplicationKeys,
    ) : Keyed {
        override fun release() {
            application.release()
            keys.release()
        }
    }
}

/** One message of a flight, kept for retransmission; [payload] is the flight's to free. */
internal sealed interface FlightItem13 {
    val payload: ReadBuffer

    class Plain(
        override val payload: ReadBuffer,
    ) : FlightItem13

    class Protected(
        override val payload: ReadBuffer,
        val protection: Dtls13RecordProtection,
    ) : FlightItem13
}

/** What one side says in one go, and says again until it is answered. */
internal class Flight13(
    val items: List<FlightItem13>,
) {
    fun release() {
        for (item in items) item.payload.freeIfNeeded()
    }
}

/** The one way the hellos went, once the peer has proven them. */
internal class Settled13(
    val conversation: Conversation,
    val keys: HandshakeKeys,
    flights: List<Flight13>,
    factory: BufferFactory,
) {
    /**
     * What we have said and may have to say again, oldest first. Until the peer is authenticated that is all of it: a server with an answer to each
     * of two hellos learns from the repeated one which is ours.
     */
    var flights: List<Flight13> = flights
        private set

    val flight: Flight13 get() = flights.last()

    /** The peer has all that came before [last]. */
    fun answerWith(last: Flight13) {
        flights = listOf(last)
    }

    /** What comes protected; a number below its first was taken in clear text. */
    val messages = HandshakeReassembler(factory, DeliveryOrder.InSequence(conversation.peerNumber))

    fun release() {
        messages.close()
        conversation.close()
        keys.release()
    }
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
    private val ownership: Ownership = Ownership.Own,
) {
    enum class Ownership { Own, Lent }

    /** The same for a step that comes from the one that has this. That one is released last. */
    fun lent() = KeyOffer(group, ecdhe, Ownership.Lent)

    fun release() {
        if (ownership == Ownership.Own) ecdhe.close()
    }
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

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.CertificateFingerprint
import com.ditchoom.webrtc.dtls.DtlsAlertCode
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.KeyExchangeGroup
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.engineCryptoAvailable
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.Certificate
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.CertificateRequest
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.CertificateVerify
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.ClientKeyExchange
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.EncryptedExtensions
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.Finished
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.OtherCertificate
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.PlaintextFinished
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.ServerHello
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.ServerHelloDone
import com.ditchoom.webrtc.dtls.handshake.HandshakeOrderTest.Step.ServerKeyExchange
import com.ditchoom.webrtc.dtls.wire.ContentType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * An endpoint is established by exactly one message sequence per role and version. A [ScriptedPeer] sends that sequence and
 * the ones around it.
 */
class HandshakeOrderTest {
    private val now = Instant.fromEpochSeconds(0)

    internal enum class Step {
        ServerHello,
        EncryptedExtensions,
        CertificateRequest,
        Certificate,
        OtherCertificate,
        CertificateVerify,
        ClientKeyExchange,
        ServerKeyExchange,
        ServerHelloDone,
        Finished,
        PlaintextFinished,
    }

    private fun certificate(seed: Int) = SelfSignedCertificate.generate(BufferFactory.managed(), Random(seed))

    private val peerIdentity by lazy { certificate(1) }
    private val otherIdentity by lazy { certificate(2) }

    private fun engine(dtls13: Boolean) =
        DtlsEngine(
            DtlsConfig(
                bufferFactory = BufferFactory.managed(),
                enableDtls13 = dtls13,
                keyExchangeGroup = KeyExchangeGroup.Secp256r1,
                random = Random(3),
            ),
        )

    /** Every subset in order, every swap, every single insertion; and every permutation when the sequence is short. */
    private fun sequencesAround(
        correct: List<Step>,
        extra: List<Step>,
    ): Set<List<Step>> {
        val out = LinkedHashSet<List<Step>>()
        for (mask in 0 until (1 shl correct.size)) {
            val subset = correct.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
            out += if (subset.size <= FULL_PERMUTATION_LIMIT) permutations(subset) else listOf(subset)
        }
        for (i in correct.indices) {
            for (j in 0 until i) {
                out +=
                    correct.toMutableList().also {
                        it[i] = correct[j]
                        it[j] = correct[i]
                    }
            }
        }
        for (step in correct + extra) {
            for (at in 0..correct.size) out += correct.toMutableList().also { it.add(at, step) }
            for (at in correct.indices) out += correct.toMutableList().also { it[at] = step }
        }
        // A message may also be missing while another one is repeated or replaced.
        for (sequence in out.toList()) {
            if (sequence.size > correct.size) for (i in sequence.indices) out += sequence.filterIndexed { k, _ -> k != i }
        }
        return out
    }

    private fun permutations(of: List<Step>): List<List<Step>> =
        if (of.size <= 1) listOf(of) else of.flatMap { head -> permutations(of - head).map { listOf(head) + it } }

    private fun check(
        name: String,
        correct: List<Step>,
        extra: List<Step>,
        run: (List<Step>, observe: (sent: List<Step>, DtlsState) -> Unit) -> Unit,
    ) {
        if (!engineCryptoAvailable()) return
        val violations = mutableListOf<String>()
        var established = 0
        val sequences = sequencesAround(correct, extra)
        for (sequence in sequences) {
            try {
                run(sequence) { sent, state ->
                    val complete = sent.size >= correct.size && sent.subList(0, correct.size) == correct
                    when {
                        state !is DtlsState.Established ->
                            if (complete) violations += "$sent: the correct handshake is not established but $state"
                        !complete -> violations += "$sent: established"
                        state.peerFingerprint != peerIdentity.fingerprint -> violations += "$sent: reports another certificate"
                        else -> established++
                    }
                }
            } catch (e: Exception) {
                violations += "$sequence: threw ${e::class.simpleName}"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "$name: ${violations.size} of ${sequences.size} sequences:\n" + violations.take(12).joinToString("\n"),
        )
        assertTrue(established > 0, "$name: the correct sequence never established, the test proves nothing")
    }

    @Test
    fun a_dtls13_server_accepts_only_the_client_authentication_sequence() =
        check(
            "1.3 server",
            listOf(Certificate, CertificateVerify, Finished),
            listOf(OtherCertificate, PlaintextFinished),
        ) { steps, observe ->
            engine(dtls13 = true).using { server ->
                server.start(DtlsRole.Server, now)
                val peer = ScriptedPeer13(DtlsRole.Client, peerIdentity)
                peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
                feed(server, steps, observe) { peer.message(it) }
            }
        }

    @Test
    fun a_dtls13_client_accepts_only_the_server_authentication_sequence() =
        check(
            "1.3 client",
            listOf(EncryptedExtensions, CertificateRequest, Certificate, CertificateVerify, Finished),
            listOf(OtherCertificate, PlaintextFinished),
        ) { steps, observe ->
            engine(dtls13 = true).using { client ->
                val peer = ScriptedPeer13(DtlsRole.Server, peerIdentity)
                val point = peer.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
                client.onDatagram(peer.serverHello(), now)
                peer.deriveFrom(point)
                feed(client, steps, observe) { peer.message(it) }
            }
        }

    @Test
    fun a_dtls12_server_accepts_only_the_client_authentication_sequence() =
        check(
            "1.2 server",
            listOf(Certificate, ClientKeyExchange, CertificateVerify, Finished),
            listOf(OtherCertificate, PlaintextFinished),
        ) { steps, observe ->
            engine(dtls13 = false).using { server ->
                server.start(DtlsRole.Server, now)
                val peer = ScriptedPeer12(DtlsRole.Client, peerIdentity)
                peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
                feed(server, steps, observe) { peer.message(it) }
            }
        }

    @Test
    fun a_dtls12_client_accepts_only_the_server_authentication_sequence() =
        check(
            "1.2 client",
            listOf(ServerHello, Certificate, ServerKeyExchange, CertificateRequest, ServerHelloDone, Finished),
            listOf(OtherCertificate, PlaintextFinished),
        ) { steps, observe ->
            engine(dtls13 = false).using { client ->
                val peer = ScriptedPeer12(DtlsRole.Server, peerIdentity)
                peer.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
                feed(client, steps, observe, onOutput = { peer.receiveClientFlight(it.records) }) { peer.message(it) }
            }
        }

    @Test
    fun dtls13_authentication_messages_count_only_when_protected() {
        if (!engineCryptoAvailable()) return
        engine(dtls13 = true).using { server ->
            server.start(DtlsRole.Server, now)
            val peer = ScriptedPeer13(DtlsRole.Client, peerIdentity)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            server.onDatagram(peer.plaintextCertificate(), now)
            server.onDatagram(peer.plaintextCertificateVerify(), now)
            val state = server.onDatagram(peer.plaintextFinished(), now).state
            assertTrue(state !is DtlsState.Established, "established by clear text records")
        }
    }

    @Test
    fun the_reported_fingerprint_is_the_verified_certificates() {
        if (!engineCryptoAvailable()) return
        val reported = mutableListOf<CertificateFingerprint>()
        engine(dtls13 = true).using { server ->
            server.start(DtlsRole.Server, now)
            val peer = ScriptedPeer13(DtlsRole.Client, peerIdentity)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            feed(server, listOf(Certificate, CertificateVerify, OtherCertificate, Finished), { _, state ->
                if (state is DtlsState.Established) reported += state.peerFingerprint
            }) { peer.message(it) }
        }
        assertEquals(emptyList(), reported.filter { it == otherIdentity.fingerprint })
    }

    @Test
    fun a_refused_handshake_is_a_typed_failure_without_a_timer() {
        if (!engineCryptoAvailable()) return
        engine(dtls13 = true).using { server ->
            server.start(DtlsRole.Server, now)
            val peer = ScriptedPeer13(DtlsRole.Client, peerIdentity)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            assertIs<DtlsEnd.Failed>(server.onDatagram(peer.finished(), now).state)
            assertEquals(null, server.nextDeadline(now))
        }
    }

    /** A server ends with [end] when a client sends the messages [after] and then what [last] makes. */
    private fun assertEnds13(
        end: DtlsEnd,
        after: List<Step>,
        last: ScriptedPeer13.() -> ReadBuffer,
    ) = engine(dtls13 = true).using { server ->
        server.start(DtlsRole.Server, now)
        val peer = ScriptedPeer13(DtlsRole.Client, peerIdentity)
        peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
        for (step in after) assertIs<DtlsState.Handshaking>(server.onDatagram(peer.message(step), now).state)
        assertEquals(end, server.onDatagram(peer.last(), now).state)
    }

    private fun assertEnds12(
        end: DtlsEnd,
        last: ScriptedPeer12.() -> ReadBuffer,
    ) = engine(dtls13 = false).using { server ->
        server.start(DtlsRole.Server, now)
        val peer = ScriptedPeer12(DtlsRole.Client, peerIdentity)
        peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
        for (step in listOf(Certificate, ClientKeyExchange, CertificateVerify)) {
            assertIs<DtlsState.Handshaking>(server.onDatagram(peer.message(step), now).state)
        }
        assertEquals(end, server.onDatagram(peer.last(), now).state)
    }

    @Test
    fun a_peer_without_the_key_of_its_certificate_has_given_no_proof() {
        if (!engineCryptoAvailable()) return
        assertEnds13(DtlsEnd.Failed.Peer.Unverified.NoProof, listOf(OtherCertificate)) { certificateVerify() }
    }

    @Test
    fun a_finished_over_another_conversation_is_no_proof() {
        if (!engineCryptoAvailable()) return
        assertEnds13(DtlsEnd.Failed.Peer.Unverified.NoProof, listOf(Certificate, CertificateVerify)) { falseFinished() }
        assertEnds12(DtlsEnd.Failed.Peer.Unverified.NoProof) { falseFinished() }
    }

    @Test
    fun an_alert_under_the_keys_of_the_handshake_says_with_which_code_the_peer_broke_off() {
        if (!engineCryptoAvailable()) return
        val refused =
            DtlsEnd.Failed.Peer.BrokeOff
                .InTheHandshake(DtlsAlertCode(48))
        assertEnds13(refused, listOf(Certificate)) { sealedInHandshake(ContentType.Alert, bytes(2, 48)) }
        assertEnds12(refused) { sealed(ContentType.Alert, bytes(2, 48)) }
    }

    private fun feed(
        engine: DtlsEngine,
        steps: List<Step>,
        observe: (List<Step>, DtlsState) -> Unit,
        onOutput: (DtlsStep) -> Unit = {},
        message: (Step) -> ReadBuffer,
    ) {
        for ((i, step) in steps.withIndex()) {
            val result = engine.onDatagram(message(step), now)
            onOutput(result)
            observe(steps.subList(0, i + 1), result.state)
        }
    }

    private fun ScriptedPeer13.message(step: Step): ReadBuffer =
        when (step) {
            EncryptedExtensions -> encryptedExtensions()
            CertificateRequest -> certificateRequest()
            Certificate -> certificate()
            OtherCertificate -> certificate(otherIdentity.derEncoded)
            CertificateVerify -> certificateVerify()
            Finished -> finished()
            PlaintextFinished -> plaintextFinished()
            ServerHello, ClientKeyExchange, ServerKeyExchange, ServerHelloDone -> error("not a DTLS 1.3 step")
        }

    private fun ScriptedPeer12.message(step: Step): ReadBuffer =
        when (step) {
            ServerHello -> serverHello()
            CertificateRequest -> certificateRequest()
            Certificate -> certificate()
            OtherCertificate -> certificate(otherIdentity.derEncoded)
            CertificateVerify -> certificateVerify()
            ClientKeyExchange -> clientKeyExchange()
            ServerKeyExchange -> serverKeyExchange()
            ServerHelloDone -> serverHelloDone()
            Finished -> finished()
            PlaintextFinished -> plaintextFinished()
            EncryptedExtensions -> error("not a DTLS 1.2 step")
        }

    private companion object {
        const val FULL_PERMUTATION_LIMIT = 4
    }
}

internal inline fun DtlsEngine.using(block: (DtlsEngine) -> Unit) =
    try {
        block(this)
    } finally {
        close()
    }

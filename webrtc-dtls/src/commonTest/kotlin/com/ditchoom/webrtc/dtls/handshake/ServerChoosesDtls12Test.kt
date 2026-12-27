@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.KeyAgreementCurve
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.DtlsVersion
import com.ditchoom.webrtc.dtls.ExpectedPeer
import com.ditchoom.webrtc.dtls.KeyExchangeGroup
import com.ditchoom.webrtc.dtls.crypto.EcdheKeyExchange
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.engineCryptoAvailable
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.NamedGroup
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Our client offers DTLS 1.3 and 1.2, or 1.2 alone. A server that has only 1.2 is answered in that, with a cookie if it asks for one. */
class ServerChoosesDtls12Test {
    private var now = Instant.fromEpochSeconds(0)
    private val identity by lazy { SelfSignedCertificate.generate(BufferFactory.managed(), Random(1)) }

    private fun client(dtls13: Boolean) =
        DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), enableDtls13 = dtls13, random = Random(3))).also {
            it.expect(ExpectedPeer.OneOf(setOf(identity.fingerprint)))
        }

    private fun groups(dtls13: Boolean) =
        listOf(NamedGroup.Secp256r1, NamedGroup.X25519)
            .filter { it == NamedGroup.Secp256r1 || (dtls13 && EcdheKeyExchange.isAvailable(KeyAgreementCurve.X25519)) }

    private fun cookie(
        size: Int,
        seed: Int = 0,
    ): ReadBuffer {
        val buffer = BufferFactory.managed().allocate(size.bytes, ByteOrder.BIG_ENDIAN)
        repeat(size) { buffer.writeByte((it * 31 + seed).toByte()) }
        buffer.resetForRead()
        return buffer
    }

    /** One clear-text message as it was sent. */
    private class Sent(
        val record: Long,
        val number: Int,
        val type: HandshakeType,
        val body: List<Int>,
    )

    private fun ReadBuffer.ints() = (0 until remaining()).map { get(position() + it).toInt() and 0xFF }

    private fun sent(records: List<ReadBuffer>): List<Sent> =
        records.flatMap { DtlsRecord.decodeAll(it)!! }.filter { it.epoch == 0 }.flatMap { record ->
            HandshakeFragment.decodeAll(record.fragment).orEmpty().map {
                Sent(record.sequenceNumber, it.messageSeq, it.msgType, it.fragmentBody.ints())
            }
        }

    /** The server's flight after [hello]. */
    private fun DtlsEngine.takesFlightOf(
        server: ScriptedPeer12,
        hello: ReadBuffer,
    ): DtlsStep {
        server.receiveClientHello(hello)
        val flight =
            listOf(
                server.serverHello(),
                server.certificate(),
                server.serverKeyExchange(),
                server.certificateRequest(),
                server.serverHelloDone(),
            )
        return flight.map { onDatagram(it, now) }.last()
    }

    private fun DtlsEngine.finishes(
        server: ScriptedPeer12,
        clientFlight: DtlsStep,
    ): DtlsState {
        server.receiveClientFlight(clientFlight.records)
        return onDatagram(server.finished(), now).state
    }

    @Test
    fun withAndWithoutACookieAndInEveryGroupWeOffer() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            for (group in groups(dtls13)) {
                for (cookieBytes in listOf(0, 1, 20, 255)) {
                    val what = "1.3 offered: $dtls13, $group, cookie of $cookieBytes"
                    val client = client(dtls13)
                    val server = ScriptedPeer12(DtlsRole.Server, identity, group)
                    var hello = client.start(DtlsRole.Client, now).records.single()
                    if (cookieBytes > 0) hello = client.onDatagram(server.helloVerifyRequest(cookie(cookieBytes)), now).records.single()
                    val state = client.finishes(server, client.takesFlightOf(server, hello))
                    assertEquals(DtlsVersion.Dtls12, assertIs<DtlsState.Established>(state, what).negotiatedVersion, what)
                    assertEquals(identity.fingerprint, state.peerFingerprint, what)
                    val said = client.send(cookie(5), now).records.single()
                    assertEquals(1, DtlsRecord.decodeAll(said)!!.single().epoch, "$what: and it seals with those keys")
                    client.close()
                }
            }
        }
    }

    /** RFC 6347 section 4.2.1. */
    @Test
    fun theHelloWithTheCookieIsTheFirstOneButForTheCookie() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            val client = client(dtls13)
            val server = ScriptedPeer12(DtlsRole.Server, identity)
            val first = sent(client.start(DtlsRole.Client, now).records).single()
            val second = sent(client.onDatagram(server.helloVerifyRequest(cookie(20)), now).records).single()
            val cookieAt = 2 + 32 + 1
            assertEquals(first.body.take(cookieAt) + 20 + cookie(20).ints() + first.body.drop(cookieAt + 1), second.body)
            assertEquals(listOf(0, 1), listOf(first.number, second.number))
            assertTrue(second.record > first.record, "a number of its own, or the server drops it as a replay")
            client.close()
        }
    }

    @Test
    fun theHelloOffersTheSuitesOfBothVersions() {
        if (!engineCryptoAvailable()) return
        val hello = DtlsRecord.decodeAll(client(dtls13 = true).start(DtlsRole.Client, now).records.single())!!.single()
        val suites = ClientHello.parse(HandshakeFragment.decodeAll(hello.fragment)!!.single().fragmentBody)!!.cipherSuites
        assertEquals(listOf(CipherSuiteId.TlsAes128GcmSha256, CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256), suites)
    }

    /** A server that speaks 1.3 as well chose 1.2, so it did not get our offer (RFC 8446 section 4.1.3). */
    @Test
    fun aServerThatCouldDoBetterIsRefused() {
        if (!engineCryptoAvailable()) return
        for (withCookie in listOf(false, true)) {
            val client = client(dtls13 = true)
            val server = ScriptedPeer12(DtlsRole.Server, identity).also { it.stampRandom() }
            var hello = client.start(DtlsRole.Client, now).records.single()
            if (withCookie) hello = client.onDatagram(server.helloVerifyRequest(cookie(20)), now).records.single()
            val step = client.takesFlightOf(server, hello)
            assertEquals(emptyList(), step.records)
            assertEquals(DtlsEnd.Failed.Peer.NotAgreed.Downgraded, client.whyUnfinished)
            client.close()
        }
    }

    /** RFC 7627 sections 5.2 and 5.3. The other derivation is not in the code, so there is nothing to go on with. */
    @Test
    fun aPeerWithoutTheExtendedMasterSecretIsRefusedInBothRoles() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            for (named in listOf(false, true)) {
                val client = client(dtls13)
                val server = ScriptedPeer12(DtlsRole.Server, identity)
                server.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
                val flight =
                    listOf(
                        server.serverHello(extendedMasterSecret = named),
                        server.certificate(),
                        server.serverKeyExchange(),
                        server.certificateRequest(),
                        server.serverHelloDone(),
                    )
                assertEquals(named, flight.flatMap { client.onDatagram(it, now).records }.isNotEmpty())
                if (!named) assertEquals(DtlsEnd.Failed.Peer.NotAgreed.NothingFits, client.whyUnfinished)
                client.close()
            }

            for (named in listOf(false, true)) {
                val answering = client(dtls13)
                answering.start(DtlsRole.Server, now)
                val hello = ScriptedPeer12(DtlsRole.Client, identity).clientHello(extendedMasterSecret = named)
                assertEquals(named, answering.onDatagram(hello, now).records.isNotEmpty())
                answering.close()
            }
        }
    }

    /** Clear text is anybody's. What the same request says again gets nothing, and different ones are paid for. */
    @Test
    fun aFloodOfRequestsGetsAHandfulOfHellos() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            val client = client(dtls13)
            client.start(DtlsRole.Client, now)
            val same = ScriptedPeer12(DtlsRole.Server, identity)
            assertEquals(1, (1..100).sumOf { client.onDatagram(same.helloVerifyRequest(cookie(20)), now).records.size })
            assertEquals(0, answersToThousandRequests(client), "none is worth more than the one that is repeated")
            client.close()

            val another = client(dtls13).also { it.start(DtlsRole.Client, now) }
            assertEquals(6, answersToThousandRequests(another))
            // The time to the next repetition is that of any flight.
            assertTrue(another.nextDeadline(now)!! <= now + 1.seconds)
            another.close()
        }
    }

    private fun answersToThousandRequests(client: DtlsEngine): Int {
        val anybody = ScriptedPeer12(DtlsRole.Server, identity)
        return (1..1_000).sumOf { client.onDatagram(anybody.helloVerifyRequest(cookie(255, seed = it)), now).records.size }
    }

    /** After it nobody asks for a cookie any more. */
    @Test
    fun aRequestAfterTheServersFlightGetsNothing() {
        if (!engineCryptoAvailable()) return
        val client = client(dtls13 = true)
        val server = ScriptedPeer12(DtlsRole.Server, identity)
        val flight = client.takesFlightOf(server, client.start(DtlsRole.Client, now).records.single())
        val late = ScriptedPeer12(DtlsRole.Server, identity).helloVerifyRequest(cookie(20))
        assertEquals(emptyList(), client.onDatagram(late, now).records)
        assertIs<DtlsState.Established>(client.finishes(server, flight))
        client.close()
    }

    /** What somebody else says in 1.2 stands beside the handshake with the real server, which speaks 1.3. */
    @Test
    fun forgedAnswersDoNotTakeUsAwayFromDtls13() {
        if (!engineCryptoAvailable()) return
        for (forged in listOf<(ScriptedPeer12) -> ReadBuffer>({ it.helloVerifyRequest(cookie(20)) }, { it.serverHello() })) {
            val client = client(dtls13 = true)
            val server =
                DtlsEngine(
                    DtlsConfig(bufferFactory = BufferFactory.managed(), keyExchangeGroup = KeyExchangeGroup.Secp256r1, random = Random(4)),
                )
            client.expect(ExpectedPeer.OneOf(setOf(server.localFingerprint)))
            server.start(DtlsRole.Server, now)
            var toServer = client.start(DtlsRole.Client, now).records
            toServer = toServer + client.onDatagram(forged(ScriptedPeer12(DtlsRole.Server, identity)), now).records
            var clientState: DtlsState = DtlsState.Handshaking
            repeat(6) {
                val toClient = toServer.flatMap { server.onDatagram(it, now).records }
                val steps = toClient.map { client.onDatagram(it, now) }
                toServer = steps.flatMap { it.records }
                clientState = steps.lastOrNull()?.state ?: clientState
            }
            assertEquals(DtlsVersion.Dtls13, assertIs<DtlsState.Established>(clientState).negotiatedVersion)
            client.close()
            server.close()
        }
    }

    /** RFC 8446 section 4.1.4: a server in 1.3 may ask for a cookie and no other group. */
    @Test
    fun aRetryThatOnlyBringsACookieIsAnswered() {
        if (!engineCryptoAvailable()) return
        val client =
            DtlsEngine(
                DtlsConfig(bufferFactory = BufferFactory.managed(), keyExchangeGroup = KeyExchangeGroup.Secp256r1, random = Random(3)),
            )
        val server = ScriptedPeer13(DtlsRole.Server, identity)
        server.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
        val again = client.onDatagram(server.helloRetryRequest(Extension(ExtensionType.Cookie, cookie(40))), now).records.single()
        val point = server.receiveClientHello(again)
        client.onDatagram(server.serverHello(), now)
        server.deriveFrom(point)
        for (message in listOf(
            server.encryptedExtensions(),
            server.certificateRequest(),
            server.certificate(),
            server.certificateVerify(),
        )) {
            client.onDatagram(message, now)
        }
        val state = client.onDatagram(server.finished(), now).state
        assertEquals(DtlsVersion.Dtls13, assertIs<DtlsState.Established>(state).negotiatedVersion)
        client.close()
    }
}

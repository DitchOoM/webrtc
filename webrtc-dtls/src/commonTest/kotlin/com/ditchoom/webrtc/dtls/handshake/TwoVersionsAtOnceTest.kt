@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.KeyAgreementCurve
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsFailureReason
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
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** The client has a handshake in each version while nobody has proven which one the server speaks, and what one of them hears is about that one. */
class TwoVersionsAtOnceTest {
    private var now = Instant.fromEpochSeconds(0)
    private val identity by lazy { SelfSignedCertificate.generate(BufferFactory.managed(), Random(1)) }
    private val another by lazy { SelfSignedCertificate.generate(BufferFactory.managed(), Random(9)) }

    private fun buffer(
        size: Int,
        seed: Int = 0,
    ): ReadBuffer {
        val buffer = BufferFactory.managed().allocate(maxOf(size, 1).bytes, ByteOrder.BIG_ENDIAN)
        repeat(size) { buffer.writeByte((it * 31 + seed).toByte()) }
        buffer.resetForRead()
        buffer.setLimit(size)
        return buffer
    }

    private fun copy(of: ReadBuffer): ReadBuffer {
        val out = BufferFactory.managed().allocate(of.remaining().bytes, ByteOrder.BIG_ENDIAN)
        for (i in 0 until of.remaining()) out.writeByte(of.get(of.position() + i))
        out.resetForRead()
        return out
    }

    /** The same message in a record of its own. */
    private fun ScriptedPeer.again(datagram: ReadBuffer): ReadBuffer =
        plainRecord(ContentType.Handshake, copy(DtlsRecord.decodeAll(copy(datagram))!!.single().fragment))

    private fun client(server: SelfSignedCertificate = identity) =
        DtlsEngine(DtlsConfig(bufferFactory = BufferFactory.managed(), keyExchangeGroup = KeyExchangeGroup.Secp256r1, random = Random(3)))
            .also { it.expect(ExpectedPeer.OneOf(setOf(server.fingerprint))) }

    private fun somebodyElse(sentinel: Boolean = false) = ScriptedPeer12(DtlsRole.Server, another).also { if (sentinel) it.stampRandom() }

    private fun ScriptedPeer12.flight() = listOf(serverHello(), certificate(), serverKeyExchange(), certificateRequest(), serverHelloDone())

    private fun DtlsEngine.timer(): List<ReadBuffer> {
        now = checkNotNull(nextDeadline(now))
        return onTimeout(now).records
    }

    private fun DtlsEngine.hears(datagrams: List<ReadBuffer>): List<ReadBuffer> = datagrams.flatMap { onDatagram(copy(it), now).records }

    private fun DtlsEngine.finishes(
        server: ScriptedPeer12,
        flight: List<ReadBuffer>,
    ): DtlsState {
        assertTrue(flight.isNotEmpty(), "no answer to the server's flight")
        server.receiveClientFlight(flight)
        return onDatagram(server.finished(), now).state
    }

    private fun assertIn12(state: DtlsState) = assertEquals(DtlsVersion.Dtls12, assertIs<DtlsState.Established>(state).negotiatedVersion)

    /** A real server in 1.3, and the state of the client when nothing moves any more. */
    private inner class With13 {
        val server =
            DtlsEngine(
                DtlsConfig(bufferFactory = BufferFactory.managed(), keyExchangeGroup = KeyExchangeGroup.Secp256r1, random = Random(4)),
            )
        val client =
            DtlsEngine(
                DtlsConfig(bufferFactory = BufferFactory.managed(), keyExchangeGroup = KeyExchangeGroup.Secp256r1, random = Random(3)),
            ).also { it.expect(ExpectedPeer.OneOf(setOf(server.localFingerprint))) }
        val hello: List<ReadBuffer>

        init {
            server.start(DtlsRole.Server, now)
            hello = client.start(DtlsRole.Client, now).records
        }

        fun meet(first: List<ReadBuffer> = hello): DtlsState {
            var toServer = first
            var state: DtlsState = DtlsState.Handshaking
            repeat(8) {
                val steps = toServer.flatMap { server.onDatagram(copy(it), now).records }.map { client.onDatagram(copy(it), now) }
                toServer = steps.flatMap(DtlsStep::records)
                state = steps.lastOrNull()?.state ?: state
            }
            return state
        }
    }

    private fun assertIn13(state: DtlsState) = assertEquals(DtlsVersion.Dtls13, assertIs<DtlsState.Established>(state).negotiatedVersion)

    @Test
    fun anAnswerIn12ThatIsNotTheServersCostsNothingIn13() {
        if (!engineCryptoAvailable()) return
        for (sentinel in listOf(true, false)) {
            val p = With13()
            assertEquals(emptyList(), p.client.hears(listOf(somebodyElse(sentinel).serverHello())))
            assertIn13(p.meet())
        }
    }

    @Test
    fun saidAgainItStillEndsNothingIn13() {
        if (!engineCryptoAvailable()) return
        for (sentinel in listOf(true, false)) {
            now = Instant.fromEpochSeconds(0)
            val p = With13()
            val other = somebodyElse(sentinel)
            val said = other.serverHello()
            p.client.hears(listOf(said))
            repeat(4) {
                p.client.timer()
                now += 100.milliseconds
                p.client.hears(listOf(other.again(said)))
            }
            assertIn13(p.meet())
        }
    }

    /** The server's own hello has the number 1 here, and only its flight is still missing. */
    @Test
    fun saidAgainItEndsNothingIn12Either() {
        if (!engineCryptoAvailable()) return
        val client = client()
        client.start(DtlsRole.Client, now)
        val server = ScriptedPeer12(DtlsRole.Server, identity)
        server.receiveClientHello(client.onDatagram(server.helloVerifyRequest(buffer(20)), now).records.single())
        val flight = server.flight()
        client.hears(flight.take(1))
        val other = somebodyElse(sentinel = true)
        val said = other.serverHello()
        client.hears(listOf(said))
        repeat(4) {
            client.timer()
            now += 100.milliseconds
            assertIs<DtlsState.Handshaking>(client.onDatagram(other.again(said), now).state)
        }
        assertIn12(client.finishes(server, client.hears(flight.map { server.again(it) })))
    }

    /** What is asked for before the server answers takes nothing from the proof of the server. */
    @Test
    fun requestsForACookieDoNotHoldUpTheServer() {
        if (!engineCryptoAvailable()) return
        for (requests in listOf(1, 6, 100)) {
            val p = With13()
            val other = somebodyElse()
            p.client.hears((1..requests).map { other.helloVerifyRequest(buffer(1, seed = it)) })
            assertIn13(p.meet())

            val client = client()
            val server = ScriptedPeer12(DtlsRole.Server, identity)
            server.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
            client.hears((1..requests).map { other.helloVerifyRequest(buffer(1, seed = it)) })
            assertIn12(client.finishes(server, client.hears(server.flight())))
        }
    }

    /** One more hello for one request, and then two hellos in each period: the first one and the one with the cookie. */
    @Test
    fun aRequestDoublesWhatIsRepeatedAndNoMore() {
        if (!engineCryptoAvailable()) return
        val alone = client()
        alone.start(DtlsRole.Client, now)
        repeat(6) { assertEquals(1, alone.timer().size) }
        now = Instant.fromEpochSeconds(0)
        val client = client()
        client.start(DtlsRole.Client, now)
        client.hears(listOf(somebodyElse().helloVerifyRequest(buffer(0))))
        val hellos = ArrayList<Duration>()
        val began = now
        while (true) {
            val sent = client.timer()
            if (now - began > 31.seconds) break
            repeat(sent.size) { hellos += now - began }
        }
        assertEquals(listOf(1, 1, 3, 3, 7, 7, 11, 11, 15, 15, 19, 19, 23, 23, 27, 27, 31, 31).map { it.seconds }, hellos)
    }

    /** Six at once, and one for every period after that, which has the length of one timer and not of two. */
    @Test
    fun answersWithACookieComeBackOneByOne() {
        if (!engineCryptoAvailable()) return
        val client = client()
        client.start(DtlsRole.Client, now)
        val other = somebodyElse()
        var seed = 0

        fun answered() = client.hears((1..50).map { other.helloVerifyRequest(buffer(2, seed = ++seed)) }).size
        assertEquals(6, answered())
        assertEquals(0, answered())
        // The timer of the first hello runs out then; the one of the hellos with a cookie, which begins anew with each of them, adds nothing.
        for (period in listOf(1, 3, 7)) {
            while (now < Instant.fromEpochSeconds(period.toLong())) client.timer()
            assertEquals(1, answered(), "after $period s")
        }
    }

    /** The work for proofs is one budget: what the handshake in 1.3 has used up is not there again for the one in 1.2. */
    @Test
    fun bothVersionsTogetherDoTheWorkOfOneHandshake() {
        if (!engineCryptoAvailable()) return
        val client = client()
        val hello = client.start(DtlsRole.Client, now).records.single()
        repeat(40) {
            val other = ScriptedPeer13(DtlsRole.Server, another)
            other.receiveClientHello(copy(hello))
            val pair = checkNotNull(EcdheKeyExchange.generateOrNull(KeyAgreementCurve.P256))
            client.hears(listOf(other.serverHello(pair.localPublicPoint)))
        }
        val server = ScriptedPeer12(DtlsRole.Server, identity)
        server.receiveClientHello(hello)
        val flight = server.flight()
        assertEquals(emptyList(), client.hears(flight), "no work is left in this period")
        var answer = emptyList<ReadBuffer>()
        while (answer.isEmpty() && now < Instant.fromEpochSeconds(30)) {
            client.timer()
            answer = client.hears(flight.map { server.again(it) })
        }
        assertIn12(client.finishes(server, answer))
    }

    /** Any order of the server's flight, so also one in which the hello is the last to come. */
    @Test
    fun aServersFlightInAnyOrderIsAnsweredAtOnce() {
        if (!engineCryptoAvailable()) return
        for (first in 0..4) {
            for (cookie in listOf(false, true)) {
                val client = client()
                val server = ScriptedPeer12(DtlsRole.Server, identity)
                var hello = client.start(DtlsRole.Client, now).records.single()
                if (cookie) hello = client.onDatagram(server.helloVerifyRequest(buffer(20)), now).records.single()
                server.receiveClientHello(hello)
                val flight = server.flight()
                val turned = flight.drop(first) + flight.take(first)
                assertIn12(client.finishes(server, client.hears(turned)))
            }
        }
    }

    @Test
    fun aRequestWithBytesBehindItsCookieIsNone() {
        if (!engineCryptoAvailable()) return
        val client = client()
        client.start(DtlsRole.Client, now)
        assertEquals(emptyList(), client.hears(listOf(somebodyElse().helloVerifyRequest(buffer(20), bytesBehind = 1))))
    }

    /** RFC 5246 section 7.4.1.4. */
    @Test
    fun anAnswerToWhatWeDidNotOfferIsNone() {
        if (!engineCryptoAvailable()) return
        for ((extension, isOffered) in listOf(
            ExtensionType(0) to false,
            ExtensionType(16) to false,
            ExtensionType.EcPointFormats to true,
        )) {
            val client = client()
            val server = ScriptedPeer12(DtlsRole.Server, identity)
            server.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
            val flight =
                listOf(server.serverHello(Extension(extension, buffer(2)))) +
                    listOf(server.certificate(), server.serverKeyExchange(), server.certificateRequest(), server.serverHelloDone())
            assertEquals(isOffered, client.hears(flight).isNotEmpty(), "$extension")
        }
    }

    /** RFC 8446 section 4.1.4. */
    @Test
    fun aRetryThatChangesNothingOrAnswersAnotherHelloIsRefused() {
        if (!engineCryptoAvailable()) return
        val cookie = Extension(ExtensionType.Cookie, buffer(8))
        val requests =
            listOf<Pair<String, (ScriptedPeer13) -> ReadBuffer>>(
                "nothing is asked for" to { it.helloRetryRequest() },
                "another suite" to { it.helloRetryRequest(cookie, suite = CipherSuiteId.TlsAes256GcmSha384) },
                "a session id we did not send" to { it.helloRetryRequest(cookie, sessionId = buffer(4)) },
                "an extension we did not offer" to { it.helloRetryRequest(cookie, Extension(ExtensionType(16), buffer(2))) },
            )
        for ((what, request) in requests) {
            val client = client()
            val server = ScriptedPeer13(DtlsRole.Server, identity)
            server.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
            assertEquals(emptyList(), client.hears(listOf(request(server))), what)
            assertEquals(DtlsFailureReason.HandshakeFailure, client.whyUnfinished, what)
        }
    }
}

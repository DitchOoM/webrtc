package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.handshake.ScriptedPeer12
import com.ditchoom.webrtc.dtls.handshake.ScriptedPeer13
import com.ditchoom.webrtc.dtls.handshake.using
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.Extension
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.NamedGroup
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.ServerHello
import com.ditchoom.webrtc.dtls.wire.Tls13Bodies
import com.ditchoom.webrtc.dtls.wire.writeView
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Datagrams that are not the peer's come first, well formed and in number, and the peer still gets its handshake. */
class JunkBeforeThePeerTest {
    private val managed = BufferFactory.managed()
    private val start = Instant.fromEpochSeconds(0)
    private var now = start

    private fun engine(
        dtls13: Boolean,
        seed: Int,
        group: KeyExchangeGroup = KeyExchangeGroup.Secp256r1,
    ) = DtlsEngine(DtlsConfig(bufferFactory = managed, enableDtls13 = dtls13, keyExchangeGroup = group, random = Random(seed)))

    private fun buffer(
        size: Int,
        write: (com.ditchoom.buffer.PlatformBuffer) -> Unit,
    ): ReadBuffer = managed.allocate(maxOf(size, 1).bytes, ByteOrder.BIG_ENDIAN).also(write).also { it.resetForRead() }

    /** [real] with other bytes at the given places. */
    private fun changed(
        real: ReadBuffer,
        vararg at: Pair<Int, Int>,
    ): ReadBuffer {
        val places = at.toMap()
        return buffer(real.remaining()) { b ->
            for (i in 0 until real.remaining()) b.writeByte(places[i]?.toByte() ?: real.get(real.position() + i))
        }
    }

    private fun together(datagrams: List<ReadBuffer>): ReadBuffer =
        buffer(datagrams.sumOf { it.remaining() }) { b -> for (d in datagrams) b.writeView(d) }

    /** Runs both to the end, time included; whether they are established. */
    private fun finish(
        client: DtlsEngine,
        server: DtlsEngine,
        toServer: List<ReadBuffer> = emptyList(),
        toClient: List<ReadBuffer> = emptyList(),
        limit: Instant = start + 30.seconds,
    ): Boolean {
        val atServer = ArrayDeque(toServer)
        val atClient = ArrayDeque(toClient)
        var clientState: DtlsState = DtlsState.Handshaking
        var serverState: DtlsState = DtlsState.Handshaking
        while (true) {
            while (atServer.isNotEmpty() || atClient.isNotEmpty()) {
                atServer.removeFirstOrNull()?.let { d ->
                    server.onDatagram(d, now).let {
                        serverState = it.state
                        atClient += it.records
                    }
                }
                atClient.removeFirstOrNull()?.let { d ->
                    client.onDatagram(d, now).let {
                        clientState = it.state
                        atServer += it.records
                    }
                }
            }
            if (clientState is DtlsState.Established && serverState is DtlsState.Established) return true
            if (clientState is DtlsState.Failed || serverState is DtlsState.Failed) return false
            now = listOfNotNull(client.nextDeadline(now), server.nextDeadline(now)).minOrNull() ?: return false
            if (now > limit) return false
            atServer += client.onTimeout(now).records
            atClient += server.onTimeout(now).records
        }
    }

    private fun bothVersions(block: (Boolean) -> Unit) {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            now = start
            block(dtls13)
        }
    }

    @Test
    fun manyServerHellosInOneDatagram() =
        bothVersions { dtls13 ->
            for (count in listOf(3, 16, 40)) {
                now = start
                engine(dtls13, 1).using { client ->
                    engine(dtls13, 2).using { server ->
                        server.start(DtlsRole.Server, now)
                        val flight = server.onDatagram(client.start(DtlsRole.Client, now).records.single(), now).records
                        val junk = together((1..count).map { changed(flight.first(), RANDOM to it, RANDOM + 1 to 0x5A) })
                        val answers = client.onDatagram(junk, now).records
                        assertTrue(finish(client, server, toServer = answers, toClient = flight), "1.3=$dtls13, $count hellos")
                        assertTrue(now - start <= 3.seconds, "1.3=$dtls13, $count hellos: ${now - start}")
                    }
                }
            }
        }

    @Test
    fun manyClientHellosInOneDatagram() =
        bothVersions { dtls13 ->
            for (count in listOf(2, 3, 16, 40)) {
                now = start
                engine(dtls13, 1).using { client ->
                    engine(dtls13, 2).using { server ->
                        server.start(DtlsRole.Server, now)
                        val hello = client.start(DtlsRole.Client, now).records.single()
                        val junk = together((1..count).map { changed(hello, RANDOM to it, RANDOM + 1 to 0x5A) })
                        val answers = server.onDatagram(junk, now).records
                        assertTrue(finish(client, server, toServer = listOf(hello), toClient = answers), "1.3=$dtls13, $count hellos")
                        assertTrue(now - start <= 7.seconds, "1.3=$dtls13, $count hellos: ${now - start}")
                    }
                }
            }
        }

    /** The server says its hello once and never again, so what the client has answered must not go. */
    @Test
    fun manyServerHellosAfterTheClientHasAnswered() =
        bothVersions { dtls13 ->
            for (count in listOf(3, 4, 40)) {
                now = start
                engine(dtls13, 1).using { client ->
                    engine(dtls13, 2).using { server ->
                        server.start(DtlsRole.Server, now)
                        val flight = server.onDatagram(client.start(DtlsRole.Client, now).records.single(), now).records
                        val answers = flight.flatMap { client.onDatagram(it, now).records }
                        now = start + 10.milliseconds
                        client.onDatagram(together((1..count).map { changed(flight.first(), RANDOM to it, RANDOM + 1 to 0x5A) }), now)
                        // DTLS 1.3 clients are established by now; the others hear of it at the next step.
                        if (!dtls13) assertTrue(finish(client, server, toServer = answers), "$count hellos")
                        if (!dtls13) assertTrue(now - start <= 1.seconds, "$count hellos: ${now - start}")
                    }
                }
            }
        }

    /** The client may be established with the first flight that answers it, and never say its hello again. */
    @Test
    fun manyClientHellosAfterTheServerHasAnswered() =
        bothVersions { dtls13 ->
            for (count in listOf(2, 3, 40)) {
                now = start
                engine(dtls13, 1).using { client ->
                    engine(dtls13, 2).using { server ->
                        server.start(DtlsRole.Server, now)
                        val hello = client.start(DtlsRole.Client, now).records.single()
                        val flight = server.onDatagram(hello, now).records
                        val junk = together((1..count).map { changed(hello, RANDOM to it, RANDOM + 1 to 0x5A) })
                        val more = server.onDatagram(junk, now).records
                        assertTrue(finish(client, server, toClient = flight + more), "1.3=$dtls13, $count hellos")
                        assertTrue(now - start <= 1.seconds, "1.3=$dtls13, $count hellos: ${now - start}")
                    }
                }
            }
        }

    /** Hellos said twice, more than there is work for, and then the peer begins. */
    @Test
    fun junkThatIsRepeatedUsesUpTheWorkOnlyForAWhile() =
        bothVersions { dtls13 ->
            engine(dtls13, 1).using { client ->
                engine(dtls13, 2).using { server ->
                    server.start(DtlsRole.Server, now)
                    val hello = client.start(DtlsRole.Client, now).records.single()

                    fun junk(
                        n: Int,
                        record: Int,
                    ) = changed(hello, RANDOM to n, RANDOM + 1 to 0x5A, RECORD to record)
                    for (n in 1..8) server.onDatagram(junk(n, n), now)
                    for (n in 11..14) for (again in 0..1) server.onDatagram(junk(n, 2 * n + again), now)
                    assertTrue(finish(client, server, toServer = listOf(hello)), "1.3=$dtls13")
                    assertTrue(now - start <= 3.seconds, "1.3=$dtls13: ${now - start}")
                }
            }
        }

    /** What does not fit is no answer: it sets no clock, and repeating it does not end a client that has not asked again. */
    @Test
    fun aHelloThatDoesNotFitLeavesTheTimerAlone() =
        bothVersions { dtls13 ->
            engine(dtls13, 1).using { client ->
                engine(dtls13, 2).using { server ->
                    server.start(DtlsRole.Server, now)
                    val flight = server.onDatagram(client.start(DtlsRole.Client, now).records.single(), now).records
                    val due = client.nextDeadline(now)
                    now = start + 10.milliseconds
                    client.onDatagram(changed(flight.first(), SERVER_SUITE to 0x7F, RECORD to 9), now)
                    assertEquals(due, client.nextDeadline(now), "1.3=$dtls13")
                    now = start + 1.seconds
                    val again = client.onTimeout(now).records
                    now = start + 1010.milliseconds
                    val state = client.onDatagram(changed(flight.first(), SERVER_SUITE to 0x7F, RECORD to 10), now).state
                    assertIs<DtlsState.Handshaking>(state, "1.3=$dtls13")
                    now = start + 1050.milliseconds
                    assertTrue(finish(client, server, toServer = again, toClient = flight), "1.3=$dtls13")
                }
            }
        }

    /** Somebody else completes its own hello's handshake as far as it can, with a certificate nobody expects. */
    @Test
    fun theEndOfAStrangersHandshakeLeavesThePeersAlone() =
        bothVersions { dtls13 ->
            engine(dtls13, 1).using { client ->
                engine(dtls13, 2).using { server ->
                    server.expect(ExpectedPeer.OneOf(setOf(client.localFingerprint)))
                    server.start(DtlsRole.Server, now)
                    val identity = SelfSignedCertificate.generate(managed, Random(9))
                    val hello = client.start(DtlsRole.Client, now).records.single()
                    val flight: List<ReadBuffer>
                    if (dtls13) {
                        val stranger = ScriptedPeer13(DtlsRole.Client, identity)
                        stranger.receiveServerFlight(server.onDatagram(stranger.clientHello(), now).records)
                        flight = server.onDatagram(hello, now).records
                        assertIs<DtlsState.Handshaking>(server.onDatagram(stranger.certificate(), now).state)
                        assertIs<DtlsState.Handshaking>(server.onDatagram(stranger.certificateVerify(), now).state)
                    } else {
                        val stranger = ScriptedPeer12(DtlsRole.Client, identity)
                        stranger.receiveServerFlight(server.onDatagram(stranger.clientHello(), now).records)
                        flight = server.onDatagram(hello, now).records
                        server.onDatagram(stranger.certificate(), now)
                        server.onDatagram(stranger.clientKeyExchange(), now)
                        server.onDatagram(stranger.certificateVerify(), now)
                        assertIs<DtlsState.Handshaking>(
                            server.onDatagram(stranger.sealed(ContentType.Alert, stranger.bytes(2, 40)), now).state,
                        )
                    }
                    assertTrue(finish(client, server, toClient = flight), "1.3=$dtls13")
                }
            }
        }

    /** The peer's description may come after its first messages. */
    @Test
    fun theExpectedPeerMayBecomeKnownDuringTheHandshake() =
        bothVersions { dtls13 ->
            for (isRight in listOf(true, false)) {
                now = start
                engine(dtls13, 1).using { client ->
                    engine(dtls13, 2).using { server ->
                        server.start(DtlsRole.Server, now)
                        val flight = server.onDatagram(client.start(DtlsRole.Client, now).records.single(), now).records
                        val answers = flight.flatMap { client.onDatagram(it, now).records }
                        val last = answers.last()
                        for (record in answers.dropLast(1)) server.onDatagram(record, now)
                        server.expect(ExpectedPeer.OneOf(setOf(if (isRight) client.localFingerprint else server.localFingerprint)))
                        val state = server.onDatagram(last, now).state
                        assertEquals(isRight, state is DtlsState.Established, "1.3=$dtls13, right=$isRight: $state")
                        if (!isRight && state is DtlsState.Failed) assertEquals(DtlsFailureReason.FingerprintMismatch, state.reason)
                    }
                }
            }
        }

    private fun helloRetryRequest(cookieBytes: Int): ReadBuffer {
        val nothing = buffer(0) {}.also { it.setLimit(0) }
        val cookie =
            buffer(2 + cookieBytes) { b ->
                b.writeShort(cookieBytes.toShort())
                repeat(cookieBytes) { b.writeByte(1) }
            }
        val extensions =
            listOf(
                Tls13Bodies.supportedVersionsServerHello(managed),
                Tls13Bodies.keyShareHelloRetryRequest(NamedGroup.X25519, managed),
                Extension(ExtensionType.Cookie, cookie),
            )
        val body =
            buffer(cookieBytes + 200) {
                ServerHello(
                    ProtocolVersion.Dtls12,
                    Tls13Bodies.helloRetryRandom(managed),
                    nothing,
                    CipherSuiteId.TlsAes128GcmSha256,
                    extensions,
                ).bodyInto(it)
            }
        val message = HandshakeMessage(HandshakeType.ServerHello, 0, body)
        val fragment = buffer(message.wireSize, message::encodeInto)
        val record = DtlsRecord(ContentType.Handshake, ProtocolVersion.Dtls12, 0, 0, fragment)
        return buffer(record.wireSize, record::encodeInto)
    }

    @Test
    fun aCookieThatDoesNotFitIsRefused() {
        if (!bothKeyExchangeGroupsAvailable()) return
        for ((size, fits) in listOf(100 to true, 3000 to true, 5000 to false, 30_000 to false)) {
            engine(dtls13 = true, seed = 1).using { client ->
                client.start(DtlsRole.Client, now)
                val step = client.onDatagram(helloRetryRequest(size), now)
                assertIs<DtlsState.Handshaking>(step.state, "$size bytes")
                assertEquals(fits, step.records.isNotEmpty(), "$size bytes")
            }
        }
    }

    /** Whatever bytes a clear-text message has, the engine answers in its own terms and never breaks down. */
    @Test
    fun noBytesOfAPeerBreakTheEngine() =
        bothVersions { dtls13 ->
            val random = Random(5)
            for (round in 0 until 300) {
                engine(dtls13, 1).using { client ->
                    engine(dtls13, 2, if (round % 2 == 0) KeyExchangeGroup.X25519 else KeyExchangeGroup.Secp256r1).using { server ->
                        server.start(DtlsRole.Server, now)

                        fun DtlsEngine.hear(datagram: ReadBuffer): List<ReadBuffer> {
                            val places =
                                List(1 + random.nextInt(3)) {
                                    MESSAGE_BODY +
                                        random.nextInt(maxOf(1, datagram.remaining() - MESSAGE_BODY))
                                }
                            val wrong =
                                changed(datagram, *places.map { it to listOf(0, 0xFF, random.nextInt(256)).random(random) }.toTypedArray())
                            for (d in listOf(wrong, datagram)) {
                                val step = onDatagram(d, now)
                                val broken = (step.state as? DtlsState.Failed)?.reason as? DtlsFailureReason.Internal
                                assertEquals(null, broken, "1.3=$dtls13, round $round, at $places")
                                if (d === datagram) return step.records
                            }
                            return emptyList()
                        }
                        var toServer = client.start(DtlsRole.Client, now).records
                        repeat(3) { toServer = toServer.flatMap { server.hear(it) }.flatMap { client.hear(it) } }
                    }
                }
            }
        }

    private companion object {
        /** Record header 13 (its number ends at 10), message header 12, version 2. */
        const val RECORD = 10
        const val MESSAGE_BODY = 25
        const val RANDOM = 27

        /** After the random and an empty session id. */
        const val SERVER_SUITE = RANDOM + 32 + 1
    }
}

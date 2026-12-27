@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.secureRandom
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.crypto.SelfSignedCertificate
import com.ditchoom.webrtc.dtls.handshake.ScriptedPeer12
import com.ditchoom.webrtc.dtls.handshake.ScriptedPeer13
import com.ditchoom.webrtc.dtls.handshake.using
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.ProtocolVersion
import com.ditchoom.webrtc.dtls.wire.writeU24
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Which datagrams count, and when: during the handshake, at its end and in an established session. */
class DatagramAcceptanceTest {
    private var now = Instant.fromEpochSeconds(0)
    private val managed = BufferFactory.managed()

    private fun config(
        dtls13: Boolean,
        seed: Int,
        factory: BufferFactory = managed,
    ) = DtlsConfig(bufferFactory = factory, enableDtls13 = dtls13, keyExchangeGroup = KeyExchangeGroup.Secp256r1, random = Random(seed))

    private fun ReadBuffer.toList(): List<Byte> {
        val p = position()
        return List(remaining()) { readByte() }.also { position(p) }
    }

    private fun buffer(bytes: List<Byte>): PlatformBuffer {
        val b = managed.allocate(maxOf(bytes.size, 1).bytes, ByteOrder.BIG_ENDIAN)
        bytes.forEach { b.writeByte(it) }
        b.resetForRead()
        b.setLimit(bytes.size)
        return b
    }

    private fun bytes(vararg v: Int) = buffer(v.map { it.toByte() })

    private fun record(
        type: ContentType,
        fragment: ReadBuffer,
        epoch: Int = 0,
    ): ReadBuffer {
        val rec = DtlsRecord(type, ProtocolVersion.Dtls12, epoch, 77, fragment)
        val out = managed.allocate(rec.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        rec.encodeInto(out)
        out.resetForRead()
        return out
    }

    private fun fragment(
        type: Int,
        messageSeq: Int,
        length: Int,
        offset: Int,
        body: List<Byte>,
    ): ReadBuffer {
        val b = managed.allocate((12 + body.size).bytes, ByteOrder.BIG_ENDIAN)
        b.writeByte(type.toByte())
        b.writeU24(length)
        b.writeShort(messageSeq.toShort())
        b.writeU24(offset)
        b.writeU24(body.size)
        body.forEach { b.writeByte(it) }
        b.resetForRead()
        return b
    }

    private class Session(
        val client: DtlsEngine,
        val server: DtlsEngine,
    )

    /** Two real engines; [toServer] and [toClient] see each datagram first and answer what is delivered instead. */
    private fun establish(
        dtls13: Boolean,
        clientFactory: BufferFactory = managed,
        serverFactory: BufferFactory = managed,
        toServer: (ReadBuffer) -> List<ReadBuffer> = { listOf(it) },
        toClient: (ReadBuffer) -> List<ReadBuffer> = { listOf(it) },
    ): Session {
        val client = DtlsEngine(config(dtls13, 1, clientFactory))
        val server = DtlsEngine(config(dtls13, 2, serverFactory))
        val atServer = ArrayDeque(client.start(DtlsRole.Client, now).records.flatMap(toServer))
        val atClient = ArrayDeque<ReadBuffer>()
        server.start(DtlsRole.Server, now)
        var clientState: DtlsState = DtlsState.Handshaking
        var serverState: DtlsState = DtlsState.Handshaking
        repeat(400) {
            when {
                atServer.isNotEmpty() ->
                    server.onDatagram(atServer.removeFirst(), now).let {
                        serverState = it.state
                        atClient += it.records.flatMap(toClient)
                    }
                atClient.isNotEmpty() ->
                    client.onDatagram(atClient.removeFirst(), now).let {
                        clientState = it.state
                        atServer += it.records.flatMap(toServer)
                    }
                clientState is DtlsState.Established && serverState is DtlsState.Established -> {
                    assertEquals(server.localFingerprint, (clientState as DtlsState.Established).peerFingerprint)
                    assertEquals(client.localFingerprint, (serverState as DtlsState.Established).peerFingerprint)
                    val expected = if (dtls13) DtlsVersion.Dtls13 else DtlsVersion.Dtls12
                    assertEquals(expected, (serverState as DtlsState.Established).negotiatedVersion)
                    return Session(client, server)
                }
                else -> {
                    now =
                        listOfNotNull(client.nextDeadline(now), server.nextDeadline(now)).minOrNull()
                            ?: error("stalled: $clientState $serverState")
                    atServer += client.onTimeout(now).records.flatMap(toServer)
                    atClient += server.onTimeout(now).records.flatMap(toClient)
                }
            }
        }
        error("no handshake: client $clientState, server $serverState")
    }

    private fun Session.assertWorks(after: String) {
        for ((from, to) in listOf(client to server, server to client)) {
            val sent = from.send(bytes(1, 2, 3), now)
            assertIs<DtlsState.Established>(sent.state, "after $after")
            val got = sent.records.flatMap { to.onDatagram(it, now).applicationData }.map { it.toList() }
            assertEquals(listOf(listOf<Byte>(1, 2, 3)), got, "application data after $after")
        }
    }

    private fun bothVersions(block: (Boolean) -> Unit) {
        if (!engineCryptoAvailable()) return
        block(true)
        block(false)
    }

    // ── after Established ──────────────────────────────────────────────────────────────────────────

    @Test
    fun handshake_records_leave_an_established_session_unchanged() =
        bothVersions { dtls13 ->
            val identity = SelfSignedCertificate.generate(managed, Random(9))
            // Well-formed bodies of every message an endpoint might act on, taken from scripted peers.
            val peer12 = ScriptedPeer12(DtlsRole.Client, identity)
            val peer12Server = ScriptedPeer12(DtlsRole.Server, identity)
            val peer13 = ScriptedPeer13(DtlsRole.Client, identity)
            val peer13Server = ScriptedPeer13(DtlsRole.Server, identity)
            val bodies =
                listOf(
                    peer12.clientHello(),
                    peer12.clientHello(extendedMasterSecret = false),
                    peer12.certificate(),
                    peer12.clientKeyExchange(),
                    peer12.certificateVerify(),
                    peer12.plaintextFinished(),
                    peer12Server.serverHello(),
                    peer12Server.serverKeyExchange(),
                    peer12Server.certificateRequest(),
                    peer12Server.serverHelloDone(),
                    peer13.clientHello(),
                    peer13Server.serverHello(),
                ).map { HandshakeFragment.decodeAll(DtlsRecord.decodeAll(it)!!.single().fragment)!!.single() }
            for (body in bodies) {
                val session = establish(dtls13)
                for (seq in 0..12) {
                    val injected = fragment(body.msgType.value, seq, body.length, 0, body.fragmentBody.toList())
                    for (engine in listOf(session.client, session.server)) {
                        assertIs<DtlsState.Established>(engine.onDatagram(record(ContentType.Handshake, injected), now).state)
                    }
                }
                session.assertWorks("clear text ${body.msgType} (1.3=$dtls13)")
            }
        }

    @Test
    fun alerts_count_only_when_they_decrypt() =
        bothVersions { dtls13 ->
            val session = establish(dtls13)
            for (alert in listOf(bytes(2, 40), bytes(1, 0), bytes(2, 0), bytes())) {
                for (epoch in 0..3) {
                    for (engine in listOf(session.client, session.server)) {
                        assertIs<DtlsState.Established>(engine.onDatagram(record(ContentType.Alert, alert, epoch), now).state)
                    }
                }
            }
            session.assertWorks("clear text alerts")
        }

    @Test
    fun clear_text_alerts_during_the_handshake_are_dropped() =
        bothVersions { dtls13 ->
            establish(
                dtls13,
                toServer = { listOf(record(ContentType.Alert, bytes(2, 40)), it, record(ContentType.Alert, bytes(2, 40))) },
                toClient = { listOf(record(ContentType.Alert, bytes(2, 40)), it, record(ContentType.Alert, bytes(2, 40))) },
            ).assertWorks("alerts around every datagram")
        }

    @Test
    fun an_authenticated_close_notify_is_a_clean_close() =
        bothVersions { dtls13 ->
            val session = establish(dtls13)
            val closing =
                session.client
                    .beginClose(now)
                    .records
                    .single()
            assertIs<DtlsEnd.Closed>(session.server.onDatagram(closing, now).state)
        }

    @Test
    fun an_authenticated_fatal_alert_ends_the_session() {
        if (!engineCryptoAvailable()) return
        val identity = SelfSignedCertificate.generate(managed, Random(9))
        DtlsEngine(config(dtls13 = true, seed = 2)).using { server ->
            val peer = ScriptedPeer13(DtlsRole.Client, identity)
            server.start(DtlsRole.Server, now)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            server.onDatagram(peer.certificate(), now)
            server.onDatagram(peer.certificateVerify(), now)
            assertIs<DtlsState.Established>(server.onDatagram(peer.finished(), now).state)
            assertEndedByAlert(server, server.onDatagram(peer.sealedApplication(ContentType.Alert, bytes(2, 40)), now).state)
        }
        DtlsEngine(config(dtls13 = false, seed = 2)).using { server ->
            val peer = ScriptedPeer12(DtlsRole.Client, identity)
            server.start(DtlsRole.Server, now)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            server.onDatagram(peer.certificate(), now)
            server.onDatagram(peer.clientKeyExchange(), now)
            server.onDatagram(peer.certificateVerify(), now)
            assertIs<DtlsState.Established>(server.onDatagram(peer.finished(), now).state)
            assertEndedByAlert(server, server.onDatagram(peer.sealed(ContentType.Alert, bytes(2, 40)), now).state)
        }
    }

    private fun assertEndedByAlert(
        engine: DtlsEngine,
        state: DtlsState,
    ) {
        assertEquals(
            DtlsEnd.Failed.Peer.BrokeOff
                .Later(DtlsAlertCode(40)),
            state,
        )
        val closed = engine.beginClose(now)
        assertEquals(
            DtlsEnd.Failed.Peer.BrokeOff
                .Later(DtlsAlertCode(40)),
            closed.state,
            "a close afterwards changes nothing",
        )
        assertEquals(0, closed.records.size)
    }

    // ── application data before the end of the handshake ───────────────────────────────────────────

    @Test
    fun application_data_is_delivered_once_established() {
        if (!engineCryptoAvailable()) return
        val identity = SelfSignedCertificate.generate(managed, Random(9))
        val early = mutableListOf<String>()
        DtlsEngine(config(dtls13 = true, seed = 2)).using { server ->
            val peer = ScriptedPeer13(DtlsRole.Client, identity)
            server.start(DtlsRole.Server, now)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            val rest: List<Pair<String, () -> ReadBuffer>> =
                listOf(
                    "Certificate" to { peer.certificate() },
                    "CertificateVerify" to peer::certificateVerify,
                    "Finished" to peer::finished,
                )
            for ((name, message) in rest) {
                val step = server.onDatagram(peer.sealedApplication(ContentType.ApplicationData, bytes(7)), now)
                if (step.applicationData.isNotEmpty()) early += "1.3 before $name"
                server.onDatagram(message(), now)
            }
            val step = server.onDatagram(peer.sealedApplication(ContentType.ApplicationData, bytes(7)), now)
            assertEquals(1, step.applicationData.size, "delivered once established")
        }
        DtlsEngine(config(dtls13 = false, seed = 2)).using { server ->
            val peer = ScriptedPeer12(DtlsRole.Client, identity)
            server.start(DtlsRole.Server, now)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            server.onDatagram(peer.certificate(), now)
            server.onDatagram(peer.clientKeyExchange(), now)
            for ((name, message) in listOf("CertificateVerify" to peer::certificateVerify, "Finished" to peer::finished)) {
                val step = server.onDatagram(peer.sealed(ContentType.ApplicationData, bytes(7)), now)
                if (step.applicationData.isNotEmpty()) early += "1.2 before $name"
                server.onDatagram(message(), now)
            }
            assertEquals(1, server.onDatagram(peer.sealed(ContentType.ApplicationData, bytes(7)), now).applicationData.size)
        }
        assertEquals(emptyList(), early)
    }

    /** What a peer has not proven ends nothing: the endpoint goes on waiting, and knows what to report if nothing better comes. */
    private fun assertRefused(
        engine: DtlsEngine,
        state: DtlsState,
        message: String,
    ) {
        assertIs<DtlsState.Handshaking>(state, message)
        assertEquals(DtlsEnd.Failed.Peer.NotAgreed.NothingFits, engine.whyUnfinished, message)
    }

    // ── invalid key shares ─────────────────────────────────────────────────────────────────────────

    @Test
    fun an_invalid_key_share_is_refused_with_its_reason() {
        if (!engineCryptoAvailable()) return
        val identity = SelfSignedCertificate.generate(managed, Random(9))
        val offCurve = bytes(4, *IntArray(64) { 1 })
        for (point in listOf(offCurve, bytes(4), bytes(), bytes(*IntArray(65)), bytes(*IntArray(200) { 4 }))) {
            val size = point.remaining()
            DtlsEngine(config(dtls13 = true, seed = 2)).using { server ->
                server.start(DtlsRole.Server, now)
                val state = server.onDatagram(ScriptedPeer13(DtlsRole.Client, identity).clientHello(point), now).state
                assertRefused(server, state, "1.3 server, point of $size bytes")
            }
            DtlsEngine(config(dtls13 = true, seed = 2)).using { client ->
                val peer = ScriptedPeer13(DtlsRole.Server, identity)
                peer.receiveClientHello(client.start(DtlsRole.Client, now).records.single())
                assertRefused(client, client.onDatagram(peer.serverHello(point), now).state, "1.3 client, point of $size bytes")
            }
            DtlsEngine(config(dtls13 = false, seed = 2)).using { server ->
                val peer = ScriptedPeer12(DtlsRole.Client, identity)
                server.start(DtlsRole.Server, now)
                peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
                server.onDatagram(peer.certificate(), now)
                assertRefused(server, server.onDatagram(peer.clientKeyExchange(point), now).state, "1.2 server, point of $size bytes")
            }
        }
    }

    // ── reassembly ─────────────────────────────────────────────────────────────────────────────────

    /** Counts what an endpoint asks its buffer factory for. */
    private class AllocationMeter(
        private val delegate: BufferFactory,
    ) : BufferFactory {
        var total = 0L
            private set

        override val allocatesNativeMemory: Boolean get() = delegate.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer = delegate.allocate(size, byteOrder).also { total += size.toIntOrThrow() }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = delegate.wrap(array, byteOrder)
    }

    private fun onceBefore(injected: List<ReadBuffer>): (ReadBuffer) -> List<ReadBuffer> {
        val pending = ArrayDeque(injected)
        return { real -> pending.toList().map { it.slice() }.also { pending.clear() } + real }
    }

    @Test
    fun reassembly_stays_inside_its_memory_limits() =
        bothVersions { dtls13 ->
            val serverMemory = AllocationMeter(managed)
            val clientMemory = AllocationMeter(managed)
            val huge = (0 until 16).map { record(ContentType.Handshake, fragment(type = 11, it, 0xFFFFFF, 0, listOf(1))) }
            establish(
                dtls13,
                clientFactory = clientMemory,
                serverFactory = serverMemory,
                toServer = onceBefore(huge),
                toClient = onceBefore(huge),
            ).assertWorks("huge declared lengths")
            assertTrue(serverMemory.total < 1_000_000, "the server allocated ${serverMemory.total} bytes")
            assertTrue(clientMemory.total < 1_000_000, "the client allocated ${clientMemory.total} bytes")
        }

    /**
     * Contradicts the real plaintext message in [real]: in its length, in its type, or only in its bytes. Always a part of a
     * message: a whole one in clear text is the message.
     */
    private fun strayBefore(real: ReadBuffer): List<ReadBuffer> {
        val f = plaintextMessage(real) ?: return emptyList()
        return listOf(
            record(ContentType.Handshake, fragment(f.msgType.value, f.messageSeq, f.length + 9, 0, listOf(1, 2))),
            record(ContentType.Handshake, fragment(99, f.messageSeq, f.length + 2, 0, listOf(9))),
            record(ContentType.Handshake, fragment(f.msgType.value, f.messageSeq, maxOf(f.length, 2), 0, listOf(77))),
        )
    }

    private fun plaintextMessage(datagram: ReadBuffer): HandshakeFragment? =
        DtlsRecord
            .decodeAll(datagram)
            ?.singleOrNull()
            ?.takeIf { it.contentType == ContentType.Handshake && it.epoch == 0 }
            ?.let { HandshakeFragment.decodeAll(it.fragment) }
            ?.singleOrNull()

    @Test
    fun a_contradicting_fragment_starts_the_message_again() =
        bothVersions { dtls13 ->
            for (kind in 0..2) {
                establish(
                    dtls13,
                    toServer = { listOfNotNull(strayBefore(it).getOrNull(kind), it) },
                    toClient = { listOfNotNull(strayBefore(it).getOrNull(kind), it) },
                ).assertWorks("stray fragments, kind $kind")
            }
        }

    /** A whole message under the number of the real one, but of another type: it is not the message, and its number is still to come. */
    @Test
    fun a_whole_message_of_another_type_does_not_use_up_the_number() =
        bothVersions { dtls13 ->
            for (type in listOf(0, 1, 2, 3, 4, 8, 11, 12, 13, 14, 15, 16, 20, 99)) {
                fun before(real: ReadBuffer): List<ReadBuffer> {
                    val f = plaintextMessage(real)?.takeIf { it.msgType.value != type } ?: return listOf(real)
                    return listOf(record(ContentType.Handshake, fragment(type, f.messageSeq, f.length, 0, f.fragmentBody.toList())), real)
                }
                establish(dtls13, toServer = ::before, toClient = ::before).assertWorks("type $type before every message")
            }
        }

    // ── the first datagram a server sees ───────────────────────────────────────────────────────────

    @Test
    fun the_first_complete_client_hello_chooses_the_version() =
        bothVersions { dtls13 ->
            val others =
                listOf(
                    bytes(),
                    bytes(0),
                    bytes(*IntArray(40) { 0xFF }),
                    record(ContentType.ApplicationData, bytes(1, 2, 3)),
                    record(ContentType.Alert, bytes(2, 40)),
                    record(ContentType.Handshake, bytes(1, 2, 3)),
                    record(ContentType.Handshake, fragment(1, 0, 40, 0, List(40) { 0 })),
                    record(ContentType.Handshake, fragment(16, 0, 1, 0, listOf(0))),
                    record(ContentType.Handshake, fragment(1, 0, 90, 0, List(20) { 3 })),
                )
            for (first in others) {
                establish(dtls13, toServer = onceBefore(listOf(first))).assertWorks("another datagram of ${first.remaining()} bytes first")
            }
        }

    /**
     * The first hello may have been damaged on the way, so a server answers each different one, up to three, and the peer proves which it sent.
     * The ICE driver decides which addresses may send one at all.
     */
    @Test
    fun a_server_answers_each_different_client_hello_up_to_a_limit() =
        bothVersions { dtls13 ->
            val other = SelfSignedCertificate.generate(managed, Random(9))
            val first =
                if (dtls13) ScriptedPeer13(DtlsRole.Client, other).clientHello() else ScriptedPeer12(DtlsRole.Client, other).clientHello()
            DtlsEngine(config(dtls13, 2)).using { server ->
                server.start(DtlsRole.Server, now)
                assertTrue(server.onDatagram(first.slice(), now).records.isNotEmpty(), "answered")
                assertTrue(server.onDatagram(first.slice(), now).records.isEmpty(), "the same again waits for the timer")
                val answered =
                    (10..19).count { seed ->
                        val client = DtlsEngine(config(dtls13, seed))
                        val steps = client.start(DtlsRole.Client, now).records.map { server.onDatagram(it, now) }
                        client.close()
                        assertTrue(steps.all { it.state is DtlsState.Handshaking })
                        steps.any { it.records.isNotEmpty() }
                    }
                assertEquals(2, answered, "with the first one three")
            }
        }

    /** The browser case: a ClientHello with a post-quantum key share does not fit one datagram. */
    @Test
    fun a_fragmented_client_hello_selects_the_version_it_offers() =
        bothVersions { dtls13 ->
            for (reversed in listOf(false, true)) {
                for (size in listOf(40, 100)) {
                    establish(dtls13, toServer = { fragmented(it, size).let { parts -> if (reversed) parts.reversed() else parts } })
                        .assertWorks("fragments of $size bytes")
                }
            }
        }

    @Test
    fun a_client_hello_as_large_as_a_post_quantum_one_is_accepted() {
        if (!engineCryptoAvailable()) return
        val identity = SelfSignedCertificate.generate(managed, Random(9))
        DtlsEngine(config(dtls13 = true, seed = 2)).using { server ->
            server.start(DtlsRole.Server, now)
            val hello = ScriptedPeer13(DtlsRole.Client, identity).clientHello(padding = 1700)
            val answers = fragmented(hello, 1200).flatMap { server.onDatagram(it, now).records }
            assertTrue(answers.size >= 5, "the server answers with its whole flight, got ${answers.size} records")
        }
    }

    /** Post-quantum certificates and real chains are tens of kilobytes; the limits have to leave room for them. */
    @Test
    fun a_long_certificate_chain_in_many_reversed_fragments_is_accepted() {
        if (!engineCryptoAvailable()) return
        val identity = SelfSignedCertificate.generate(managed, Random(9))
        DtlsEngine(config(dtls13 = true, seed = 2)).using { server ->
            server.start(DtlsRole.Server, now)
            val peer = ScriptedPeer13(DtlsRole.Client, identity)
            peer.receiveServerFlight(server.onDatagram(peer.clientHello(), now).records)
            for (part in peer.longCertificateChain(extraBytes = 28_000, fragmentBytes = 1100)) server.onDatagram(part, now)
            server.onDatagram(peer.certificateVerify(), now)
            val state = assertIs<DtlsState.Established>(server.onDatagram(peer.finished(), now).state)
            assertEquals(identity.fingerprint, state.peerFingerprint)
        }
    }

    /** [datagram] as its sender would repeat it. */
    private fun inRecord(
        datagram: ReadBuffer,
        number: Int,
    ) = buffer(datagram.toList().toMutableList().also { it[10] = number.toByte() })

    /** Hellos that all look right and differ in one byte of the random, a thousand of them: a server's answers, a client's memory. */
    @Test
    fun a_flood_of_different_hellos_costs_a_fixed_amount() =
        bothVersions { dtls13 ->
            fun variants(hello: ReadBuffer) =
                (0 until 1000).map { i ->
                    val bytes = hello.toList().toMutableList()
                    bytes[13 + 12 + 2] = i.toByte() // the random
                    bytes[13 + 12 + 3] = (i shr 8).toByte()
                    buffer(bytes)
                }
            val client = DtlsEngine(config(dtls13, 1))
            val hello = client.start(DtlsRole.Client, now).records.single()
            val memory = AllocationMeter(managed)
            DtlsEngine(config(dtls13, 2, memory)).using { server ->
                server.start(DtlsRole.Server, now)
                val flight = server.onDatagram(hello.slice(), now).records.size
                val sent = variants(hello).sumOf { server.onDatagram(it, now).records.size }
                assertTrue(sent <= 5 * flight, "1.3=$dtls13: $sent records in answer, a flight has $flight")
                server.onDatagram(inRecord(hello, 100), now)
                val due = checkNotNull(server.nextDeadline(now))
                val repeated = server.onTimeout(due).records
                assertEquals(flight, repeated.size, "only one flight is repeated")
                assertTrue(repeated.any { client.onDatagram(it, due).records.isNotEmpty() }, "1.3=$dtls13: the peer's")
            }
            client.close()
            assertTrue(memory.total < 2_000_000, "1.3=$dtls13: the server allocated ${memory.total} bytes")
            DtlsEngine(config(dtls13, 2)).using { server ->
                val mine = AllocationMeter(managed)
                DtlsEngine(config(dtls13, 1, mine)).using { other ->
                    server.start(DtlsRole.Server, now)
                    val serverHello = server.onDatagram(other.start(DtlsRole.Client, now).records.single(), now).records.first()
                    for (variant in variants(serverHello)) assertIs<DtlsState.Handshaking>(other.onDatagram(variant, now).state)
                    assertTrue(mine.total < 1_000_000, "1.3=$dtls13: the client allocated ${mine.total} bytes")
                }
            }
        }

    private fun fragmented(
        datagram: ReadBuffer,
        size: Int,
    ): List<ReadBuffer> {
        val f = plaintextMessage(datagram) ?: return listOf(datagram)
        return f.fragmentBody.toList().chunked(size).mapIndexed { i, part ->
            record(ContentType.Handshake, fragment(f.msgType.value, f.messageSeq, f.length, i * size, part))
        }
    }

    @Test
    fun the_default_randomness_is_the_platform_csprng() {
        assertSame(secureRandom, DtlsConfig().random)
    }

    /** A ClientHello is never for a client and a ServerHello never for a server: dropped, and the handshake goes on. */
    @Test
    fun a_hello_in_the_wrong_direction_is_dropped() =
        bothVersions { dtls13 ->
            val identity = SelfSignedCertificate.generate(managed, Random(9))
            val clientHello =
                if (dtls13) {
                    ScriptedPeer13(
                        DtlsRole.Client,
                        identity,
                    ).clientHello()
                } else {
                    ScriptedPeer12(DtlsRole.Client, identity).clientHello()
                }
            val serverHello =
                if (dtls13) {
                    ScriptedPeer13(
                        DtlsRole.Server,
                        identity,
                    ).serverHello()
                } else {
                    ScriptedPeer12(DtlsRole.Server, identity).serverHello()
                }
            establish(dtls13, toServer = onceBefore(listOf(serverHello)), toClient = onceBefore(listOf(clientHello)))
                .assertWorks("a hello in the wrong direction")
        }

    // ── loss, duplication and reordering of every datagram ─────────────────────────────────────────

    @Test
    fun every_datagram_may_be_lost_duplicated_or_late() =
        bothVersions { dtls13 ->
            var count = 0
            establish(dtls13, toServer = { listOf(it).also { count++ } }, toClient = { listOf(it).also { count++ } })
            assertTrue(count >= 7)
            for (victim in 0 until count) {
                for (fault in listOf("lost", "twice", "late")) {
                    now = Instant.fromEpochSeconds(0)
                    var index = 0
                    val held = mutableMapOf<String, ReadBuffer>()

                    fun fault(
                        direction: String,
                        datagram: ReadBuffer,
                    ): List<ReadBuffer> {
                        val late = listOfNotNull(held.remove(direction))
                        if (index++ != victim) return listOf(datagram) + late
                        return when (fault) {
                            "lost" -> late
                            "twice" -> listOf(datagram.slice(), datagram.slice()) + late
                            else -> late.also { held[direction] = datagram }
                        }
                    }
                    establish(dtls13, toServer = { fault("server", it) }, toClient = { fault("client", it) })
                        .assertWorks("datagram $victim $fault")
                    assertTrue(now <= Instant.fromEpochSeconds(0) + 10.seconds, "datagram $victim $fault took until $now")
                }
            }
        }
}

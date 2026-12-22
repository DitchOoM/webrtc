@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.handshake

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsFailureReason
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.DtlsState
import com.ditchoom.webrtc.dtls.DtlsStep
import com.ditchoom.webrtc.dtls.DtlsVersion
import com.ditchoom.webrtc.dtls.engineCryptoAvailable
import com.ditchoom.webrtc.dtls.wire.CipherSuiteId
import com.ditchoom.webrtc.dtls.wire.ClientHello
import com.ditchoom.webrtc.dtls.wire.ContentType
import com.ditchoom.webrtc.dtls.wire.DtlsRecord
import com.ditchoom.webrtc.dtls.wire.ExtensionType
import com.ditchoom.webrtc.dtls.wire.HandshakeFragment
import com.ditchoom.webrtc.dtls.wire.HandshakeMessage
import com.ditchoom.webrtc.dtls.wire.HandshakeType
import com.ditchoom.webrtc.dtls.wire.writeView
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

/**
 * **DTLS 1.3 → 1.2 downgrade detection, proven end-to-end through two real [DtlsEngine]s** (RFC 8446
 * §4.1.3 / RFC 9147). The sentinel unit test ([DtlsDowngradeSentinelTest]) proves each half in isolation
 * — the server *stamps* the sentinel, and a client *rejects* a hand-crafted ServerHello carrying it. This
 * test closes the loop: it drives a genuine 1.3-capable client against a genuine 1.3-capable server and
 * shows that the client engine takes no 1.2 and gives [DtlsFailureReason.DowngradeDetected] as the reason — but only
 * when an on-path attacker is present.
 *
 * **Why it takes an attacker.** A server that has only 1.2 chooses it and leaves its random alone, and the client goes on in 1.2
 * ([ServerChoosesDtls12Test]). A server stamps the sentinel iff *it* speaks 1.3, and then it would have chosen 1.3 had our offer reached it. So
 * the sentinel in an answer to our offer means that somebody changed the offer on the way.
 *
 * **The reproduced attack.** Both engines are 1.3-capable. An in-flight MITM ([stripDtls13FromFlight])
 * forges a 1.2-only ClientHello out of the client's real one before it reaches the server: it strips the
 * `supported_versions` (0xFEFC) and `key_share` extensions and substitutes the 1.2 WebRTC cipher suite
 * (0xC02B) for the client's 1.3-only offer (0x1301) — exactly the ClientHello a real 1.3-capable browser,
 * which lists both suites, would present once its 1.3 offer is stripped. The server, seeing a ClientHello
 * that no longer offers 1.3, selects its DTLS 1.2 FSM and — being itself 1.3-capable — stamps the
 * `DOWNGRD\x01` sentinel into its ServerHello.Random. That ServerHello reaches the **untampered** real 1.3
 * client, which offered 1.3, sees a lower selected version carrying the sentinel, and correctly rejects it
 * as [DowngradeDetected].
 *
 * All deterministic: seeded [Random], virtual [Instant] clock, no `Clock.System`/`Random.Default`, no
 * network, zero wall-clock. The drive loop is bounded by an iteration [guard] so a non-converging exchange
 * fails loudly instead of hanging (directive #4).
 */
class DtlsDowngradeE2ETest {
    private val epoch = Instant.fromEpochSeconds(0)

    /**
     * Which datagrams on the client→server path the MITM rewrites. [None] is the honest network (the
     * positive control); [StripDtls13] is the active attacker that removes the 1.3 offer from every
     * ClientHello it sees.
     */
    private enum class Attack { None, StripDtls13 }

    /** How each engine stands when both are established, one has failed, or the time for a handshake is over. */
    private class Outcome(
        val client: DtlsState,
        val server: DtlsState,
        /** Of the client. */
        val whyUnfinished: DtlsFailureReason,
    )

    // ── the three proofs ─────────────────────────────────────────────────────────────────────────

    /**
     * THE PROOF (audit #5a): an active on-path attacker that strips the 1.3 offer from the ClientHello is
     * detected end-to-end. Two real 1.3-capable engines; the MITM downshifts the server to 1.2; the
     * untampered 1.3 client takes no 1.2 from a server that wrote the sentinel, and names that as the reason when its time is over — never a
     * silent fallback. Every seed.
     */
    @Test
    fun a_stripped_1_3_offer_is_detected_as_a_downgrade_end_to_end() {
        if (!engineCryptoAvailable()) return
        for (seed in 0L until 32L) {
            val o = drive(attack = Attack.StripDtls13, clientDtls13 = true, serverDtls13 = true, seed = seed)
            assertTrue(o.client !is DtlsState.Established && o.server !is DtlsState.Established, "seed=$seed: ${o.client}, ${o.server}")
            assertEquals(DtlsFailureReason.DowngradeDetected, o.whyUnfinished, "seed=$seed")
        }
    }

    /**
     * POSITIVE CONTROL: with **no** attacker, the very same two 1.3-capable engines complete a full
     * mutually-authenticated handshake and both reach [DtlsState.Established] negotiating **DTLS 1.3** —
     * proving the harness itself never spuriously downgrades and the `DowngradeDetected` above is caused by
     * the MITM, not by the drive loop.
     */
    @Test
    fun without_the_attacker_both_engines_establish_dtls_1_3() {
        if (!engineCryptoAvailable()) return
        for (seed in 0L until 32L) {
            val o = drive(attack = Attack.None, clientDtls13 = true, serverDtls13 = true, seed = seed)
            val client =
                assertIs<DtlsState.Established>(o.client, "seed=$seed: an unattacked 1.3 handshake must establish, client was ${o.client}")
            val server =
                assertIs<DtlsState.Established>(o.server, "seed=$seed: an unattacked 1.3 handshake must establish, server was ${o.server}")
            assertEquals(DtlsVersion.Dtls13, client.negotiatedVersion, "seed=$seed: the client negotiated 1.3")
            assertEquals(DtlsVersion.Dtls13, server.negotiatedVersion, "seed=$seed: the server negotiated 1.3")
        }
    }

    /**
     * The same attack against a server that has only 1.2, which leaves no sentinel. Nothing is gained by it: each side's proof covers the hello as
     * it knows it, and they do not agree.
     */
    @Test
    fun a_stripped_offer_against_a_1_2_only_server_establishes_nothing() {
        if (!engineCryptoAvailable()) return
        for (seed in 0L until 32L) {
            val o = drive(attack = Attack.StripDtls13, clientDtls13 = true, serverDtls13 = false, seed = seed)
            assertTrue(o.client !is DtlsState.Established && o.server !is DtlsState.Established, "seed=$seed: ${o.client}, ${o.server}")
        }
    }

    @Test
    fun without_the_attacker_a_1_2_only_server_gets_1_2() {
        if (!engineCryptoAvailable()) return
        for (seed in 0L until 32L) {
            val o = drive(attack = Attack.None, clientDtls13 = true, serverDtls13 = false, seed = seed)
            assertEquals(DtlsVersion.Dtls12, assertIs<DtlsState.Established>(o.client, "seed=$seed").negotiatedVersion)
            assertEquals(DtlsVersion.Dtls12, assertIs<DtlsState.Established>(o.server, "seed=$seed").negotiatedVersion)
        }
    }

    // ── when a peer's repeated answer ends the handshake ─────────────────────────────────────────

    /** A wire with [latency] each way, and [onHello] for what arrives of each ClientHello. Answers how both sides stand and the time, when nothing is left to wait for or one side has ended. */
    private fun overAWire(
        clientDtls13: Boolean,
        serverDtls13: Boolean,
        latency: Duration,
        onHello: (number: Int, hello: ReadBuffer) -> List<ReadBuffer>,
    ): Pair<Outcome, Duration> {
        val factory = BufferFactory.managed()
        val client = DtlsEngine(DtlsConfig(bufferFactory = factory, enableDtls13 = clientDtls13, random = Random(1)))
        val server = DtlsEngine(DtlsConfig(bufferFactory = factory, enableDtls13 = serverDtls13, random = Random(2)))
        val wire = ArrayDeque<Triple<Instant, DtlsEngine, ReadBuffer>>()
        val states = hashMapOf<DtlsEngine, DtlsState>(client to DtlsState.Handshaking, server to DtlsState.Handshaking)
        var now = epoch
        var hellos = 0

        fun ship(
            from: DtlsEngine,
            step: DtlsStep,
        ) {
            states[from] = step.state
            for (record in step.records) {
                val isHello = from === client && isClientHello(record)
                val arriving = if (isHello) onHello(hellos++, record) else listOf(record)
                for (datagram in arriving) wire += Triple(now + latency, if (from === client) server else client, datagram)
            }
        }
        try {
            ship(client, client.start(DtlsRole.Client, now))
            server.start(DtlsRole.Server, now)
            while (states.values.none { it is DtlsState.Failed } && !states.values.all { it is DtlsState.Established }) {
                val next = listOfNotNull(client.nextDeadline(now), server.nextDeadline(now), wire.firstOrNull()?.first).minOrNull() ?: break
                now = next
                if (now - epoch > DtlsConfig().handshakeTimeout) break
                while (wire.firstOrNull()?.let { it.first <= now } == true) {
                    val (_, to, datagram) = wire.removeFirst()
                    ship(to, to.onDatagram(datagram, now))
                }
                for (engine in listOf(client, server)) {
                    if (engine.nextDeadline(now)?.let { it <= now } ==
                        true
                    ) {
                        ship(engine, engine.onTimeout(now))
                    }
                }
            }
            return Outcome(states.getValue(client), states.getValue(server), client.whyUnfinished) to now - epoch
        } finally {
            client.close()
            server.close()
        }
    }

    private fun isClientHello(datagram: ReadBuffer): Boolean =
        DtlsRecord
            .decodeAll(datagram)
            ?.singleOrNull()
            ?.takeIf { it.epoch == 0 && it.contentType == ContentType.Handshake }
            ?.let { HandshakeFragment.decodeAll(it.fragment)?.singleOrNull()?.msgType } == HandshakeType.ClientHello

    /** The same hello with cipher suites nobody has, in record [record]. */
    private fun unusable(
        hello: ReadBuffer,
        record: Int,
    ): ReadBuffer {
        val copy = BufferFactory.managed().allocate(hello.remaining().bytes, ByteOrder.BIG_ENDIAN)
        // Record header 13, message header 12, version 2, random 32, two empty vectors, length 2, first byte of the suite.
        val suite = 13 + 12 + 2 + 32 + 2 + 2
        val suites = suite until suite + hello.get(hello.position() + suite - 1) step 2
        for (i in 0 until hello.remaining()) {
            copy.writeByte(
                when (i) {
                    10 -> record.toByte()
                    in suites -> 0x7F
                    else -> hello.get(hello.position() + i)
                },
            )
        }
        copy.resetForRead()
        return copy
    }

    /** Nothing that the client offers is any use to the server. */
    @Test
    fun a_peer_without_a_common_cipher_is_reported_at_its_first_repetition() {
        if (!engineCryptoAvailable()) return
        val (end, after) =
            overAWire(clientDtls13 = true, serverDtls13 = false, latency = 10.milliseconds) { number, hello ->
                listOf(unusable(hello, record = number))
            }
        assertEquals(DtlsFailureReason.HandshakeFailure, assertIs<DtlsState.Failed>(end.server).reason)
        assertTrue(after <= 1.seconds + 10.milliseconds, "after $after")
    }

    /**
     * The peer stays at an answer that does not fit, whatever we say. That is in clear text and could be anybody's, so the client goes on offering
     * until the time for the handshake is over, and then it knows why there was none.
     */
    @Test
    fun a_client_whose_offer_never_arrives_says_so_at_the_end() {
        if (!engineCryptoAvailable()) return
        val (end, after) =
            overAWire(clientDtls13 = true, serverDtls13 = true, latency = 10.milliseconds) { _, hello ->
                listOf(stripDtls13FromFlight(hello, BufferFactory.managed()))
            }
        assertIs<DtlsState.Handshaking>(end.client)
        assertEquals(DtlsFailureReason.DowngradeDetected, end.whyUnfinished)
        assertTrue(after >= DtlsConfig().handshakeTimeout, "after $after")
    }

    /** Our offer was lost on the way, and the server repeats its answer to what was left of it before our next hello gets there. */
    @Test
    fun a_repeated_answer_to_a_damaged_hello_does_not_end_the_handshake() {
        if (!engineCryptoAvailable()) return
        val (end, after) =
            overAWire(clientDtls13 = true, serverDtls13 = true, latency = 300.milliseconds) { number, hello ->
                listOf(if (number == 0) stripDtls13FromFlight(hello, BufferFactory.managed()) else hello)
            }
        assertEquals(DtlsVersion.Dtls13, assertIs<DtlsState.Established>(end.client, "after $after").negotiatedVersion)
        assertIs<DtlsState.Established>(end.server)
    }

    /** However many hellos are lost after the damaged one. */
    @Test
    fun a_damaged_hello_and_the_loss_of_the_next_two_only_cost_time() {
        if (!engineCryptoAvailable()) return
        val (end, after) =
            overAWire(clientDtls13 = true, serverDtls13 = true, latency = 300.milliseconds) { number, hello ->
                when (number) {
                    0 -> listOf(stripDtls13FromFlight(hello, BufferFactory.managed()))
                    1, 2 -> emptyList()
                    else -> listOf(hello)
                }
            }
        assertEquals(DtlsVersion.Dtls13, assertIs<DtlsState.Established>(end.client, "after $after").negotiatedVersion)
    }

    @Test
    fun two_unusable_hellos_at_once_do_not_keep_the_true_one_out() {
        if (!engineCryptoAvailable()) return
        for (dtls13 in listOf(true, false)) {
            val (end, _) =
                overAWire(clientDtls13 = dtls13, serverDtls13 = dtls13, latency = 10.milliseconds) { number, hello ->
                    if (number == 0) listOf(unusable(hello, record = 50), unusable(hello, record = 51), hello) else listOf(hello)
                }
            assertIs<DtlsState.Established>(end.client, "1.3=$dtls13")
            assertIs<DtlsState.Established>(end.server, "1.3=$dtls13")
        }
    }

    // ── the two-engine drive loop (an in-memory pipe with an optional on-path attacker) ──────────

    /**
     * Drive one full handshake between two real engines over an in-memory, lossless pipe. On the
     * client→server path an [attack] of [Attack.StripDtls13] rewrites every ClientHello to remove its 1.3
     * offer (the MITM). Delivery is immediate; the virtual clock advances to the nearest armed timer only
     * when both queues drain. Bounded by [guard] iterations (directive #4: a watchdog, never a wall-clock).
     */
    private fun drive(
        attack: Attack,
        clientDtls13: Boolean,
        serverDtls13: Boolean,
        seed: Long,
    ): Outcome {
        val factory = BufferFactory.managed()
        val client = DtlsEngine(DtlsConfig(bufferFactory = factory, enableDtls13 = clientDtls13, random = Random(seed xor 0x1111)))
        val server = DtlsEngine(DtlsConfig(bufferFactory = factory, enableDtls13 = serverDtls13, random = Random(seed xor 0x2222)))
        var clientState: DtlsState = DtlsState.Handshaking
        var serverState: DtlsState = DtlsState.Handshaking
        try {
            var now = epoch
            val toServer = ArrayDeque<ReadBuffer>()
            val toClient = ArrayDeque<ReadBuffer>()

            // The MITM: on the client→server path, strip the 1.3 offer from any ClientHello; else verbatim.
            fun toServer(records: List<ReadBuffer>) {
                for (r in records) toServer.addLast(if (attack == Attack.StripDtls13) stripDtls13FromFlight(r, factory) else r)
            }

            toServer(client.start(DtlsRole.Client, now).records)
            server.start(DtlsRole.Server, now) // the server emits nothing until the ClientHello arrives

            fun outcome() = Outcome(clientState, serverState, client.whyUnfinished)

            var guard = 0
            while (true) {
                check(guard++ < 500) { "downgrade drive loop did not converge (client=$clientState server=$serverState)" }
                var delivered = false
                while (toServer.isNotEmpty()) {
                    val step = server.onDatagram(toServer.removeFirst(), now)
                    serverState = step.state
                    for (r in step.records) toClient.addLast(r)
                    delivered = true
                }
                while (toClient.isNotEmpty()) {
                    val step = client.onDatagram(toClient.removeFirst(), now)
                    clientState = step.state
                    toServer(step.records)
                    delivered = true
                }
                if (clientState is DtlsState.Failed || serverState is DtlsState.Failed) return outcome()
                if (clientState is DtlsState.Established && serverState is DtlsState.Established) return outcome()
                if (delivered) continue // exchange everything within this instant before advancing the clock

                val next =
                    listOfNotNull(client.nextDeadline(now), server.nextDeadline(now)).minOrNull()
                        ?: return outcome() // no timer armed and not both-established → done (or wedged)
                now = next
                if (now - epoch > DtlsConfig().handshakeTimeout) return outcome()
                if (client.nextDeadline(now)?.let { it <= now } == true) toServer(client.onTimeout(now).records)
                if (server.nextDeadline(now)?.let { it <= now } == true) for (r in server.onTimeout(now).records) toClient.addLast(r)
            }
        } finally {
            client.close()
            server.close()
        }
    }

    // ── the on-path attacker's tamper (RFC 8446 §4.1.3): strip supported_versions + key_share ─────

    /**
     * Rewrite a client→server datagram to remove the DTLS 1.3 offer: for every complete ClientHello it
     * carries, drop the `supported_versions` (0xFEFC) and `key_share` extensions and re-encode. Records
     * that are not a complete ClientHello (and datagrams with none) pass through byte-for-byte. This is the
     * minimal on-path mutation that makes a 1.3-capable server believe its peer is 1.2-only. Array-free —
     * buffers and slice views only (directive #1).
     */
    private fun stripDtls13FromFlight(
        datagram: ReadBuffer,
        factory: BufferFactory,
    ): ReadBuffer {
        val records = DtlsRecord.decodeAll(datagram) ?: return datagram
        val rebuilt = ArrayList<ReadBuffer>(records.size)
        var changed = false
        for (rec in records) {
            val stripped = strippedClientHelloRecord(rec, factory)
            if (stripped != null) {
                rebuilt += stripped
                changed = true
            } else {
                rebuilt += encodeVerbatim(rec, factory)
            }
        }
        if (!changed) return datagram
        val total = rebuilt.sumOf { it.remaining() }
        val out = factory.allocate(total.bytes, ByteOrder.BIG_ENDIAN)
        for (r in rebuilt) out.writeView(r)
        out.resetForRead()
        return out
    }

    /**
     * If [rec] is a Handshake record whose sole fragment is a *complete* ClientHello, return a new record
     * carrying that ClientHello with `supported_versions` + `key_share` removed (same message_seq and same
     * record header). Otherwise null (the caller re-emits the record verbatim).
     */
    private fun strippedClientHelloRecord(
        rec: DtlsRecord,
        factory: BufferFactory,
    ): ReadBuffer? {
        if (rec.contentType.value != ContentType.Handshake.value) return null
        val fragments = HandshakeFragment.decodeAll(rec.fragment) ?: return null
        if (fragments.size != 1) return null
        val f = fragments[0]
        if (f.msgType.value != HandshakeType.ClientHello.value) return null
        if (f.fragmentOffset != 0 || f.fragmentLength != f.length) return null // must be a whole message
        val ch = ClientHello.parse(f.fragmentBody) ?: return null

        val filtered =
            ch.extensions.filter {
                it.type.value != ExtensionType.SupportedVersions.value && it.type.value != ExtensionType.KeyShare.value
            }
        // Forge a 1.2-only ClientHello: our minimal engine client offers just the 1.3 suite (0x1301), so on
        // top of stripping the two 1.3 extensions the attacker also substitutes the 1.2 WebRTC suite (0xC02B)
        // — exactly the ClientHello a real 1.3-capable browser (which lists both suites) would present once
        // its 1.3 offer is stripped. Without it the 1.2 server rejects the hello (no shared cipher) and never
        // gets to stamp the sentinel — the attack requires the server to actually negotiate 1.2.
        val downgradedSuites = listOf(CipherSuiteId.TlsEcdheEcdsaAes128GcmSha256)
        val newCh = ClientHello(ch.version, ch.random, ch.sessionId, ch.cookie, downgradedSuites, filtered)

        val body = factory.allocate(2048.bytes, ByteOrder.BIG_ENDIAN)
        newCh.bodyInto(body)
        body.resetForRead()

        val message = HandshakeMessage(HandshakeType.ClientHello, f.messageSeq, body)
        val fragment = factory.allocate(message.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        message.encodeInto(fragment)
        fragment.resetForRead()

        val newRec = DtlsRecord(rec.contentType, rec.version, rec.epoch, rec.sequenceNumber, fragment)
        val out = factory.allocate(newRec.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        newRec.encodeInto(out)
        out.resetForRead()
        return out
    }

    /** Re-encode a decoded record byte-for-byte (an untouched record on the tampered path). */
    private fun encodeVerbatim(
        rec: DtlsRecord,
        factory: BufferFactory,
    ): ReadBuffer {
        val out = factory.allocate(rec.wireSize.bytes, ByteOrder.BIG_ENDIAN)
        rec.encodeInto(out)
        out.resetForRead()
        return out
    }
}

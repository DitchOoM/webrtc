@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.dtls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A damaged copy of any datagram of a handshake, before or after the intact one or in its place, does not end the handshake. */
class DamagedHandshakeTest {
    /** In [OnlyTheClientHas13] the client offers both versions and gets 1.2. */
    private enum class Shape { Dtls12, OnlyTheClientHas13, Dtls13, Dtls13WithRetry }

    private enum class Sender { Client, Server }

    private val clientKey = PeerKey.v4(5000, 0x0A000101L)
    private val serverKey = PeerKey.v4(5001, 0x0A000102L)

    private class Run(
        val established: Boolean,
        val states: String,
        val atMillis: Long,
        /** What each side sent, in order. */
        val sent: Map<Sender, List<ByteArray>>,
    )

    private fun handshake(
        shape: Shape,
        fates: Map<Sender, Impairment> = emptyMap(),
        memory: Map<Sender, BufferFactory> = emptyMap(),
    ): Run {
        val net = VirtualDatagramNet(BufferFactory.Default, latencyNanos = 10 * MS)
        val sent = Sender.entries.associateWith { ArrayList<ByteArray>() }

        val engines = HashMap<Sender, DtlsEngine>()

        fun side(sender: Sender): Triple<DtlsMachine, DatagramHost, ImpairedLink> {
            val client = sender == Sender.Client
            val factory = memory[sender] ?: BufferFactory.Default
            val (local, peer) = if (client) clientKey to serverKey else serverKey to clientKey
            val retry = shape == Shape.Dtls13WithRetry
            val config =
                DtlsConfig(
                    bufferFactory = factory,
                    enableDtls13 = shape != Shape.Dtls12 && (client || shape != Shape.OnlyTheClientHas13),
                    keyExchangeGroup = if (client || !retry) KeyExchangeGroup.Secp256r1 else KeyExchangeGroup.X25519,
                    maxDatagramSize = 1200,
                    random = Random(if (client) 11 else 12),
                )
            val role = if (client) DtlsRole.Client else DtlsRole.Server
            val engine = DtlsEngine(config).also { engines[sender] = it }
            val machine = DtlsMachine(engine, role, local, peer, PayloadPeer(local, peer), factory, 1200)
            val link = ImpairedLink(net, net.link(local), BufferFactory.Default, fates[sender] ?: Impairment.Clean)
            link.tap = { sent.getValue(sender) += it }
            return Triple(machine, DatagramHost(machine, BufferFactory.Default).also { it.add(local, link) }, link)
        }
        val (client, clientHost, clientLink) = side(Sender.Client)
        val (server, serverHost, serverLink) = side(Sender.Server)
        // As in a session: each side has the other's fingerprint from its description.
        engines.getValue(Sender.Client).expect(ExpectedPeer.OneOf(setOf(server.localFingerprint)))
        engines.getValue(Sender.Server).expect(ExpectedPeer.OneOf(setOf(client.localFingerprint)))

        fun done() = client.state is DtlsState.Established && server.state is DtlsState.Established
        val limit = Nanos(LIMIT_MILLIS * MS)
        val established = net.run(listOf(clientHost, serverHost), limit, listOf(clientLink, serverLink)) { done() }
        if (established) {
            assertEquals(server.localFingerprint, (client.state as DtlsState.Established).peerFingerprint)
            assertEquals(client.localFingerprint, (server.state as DtlsState.Established).peerFingerprint)
        }
        if (!established) {
            val now = net.now.toInstant()
            for ((side, engine) in engines) {
                val isDone = (if (side == Sender.Client) client else server).state is DtlsState.Established
                assertTrue(
                    isDone || engine.nextDeadline(now) != null,
                    "a side that is not done has a timer: $side, ${client.state::class.simpleName}, ${server.state::class.simpleName}",
                )
            }
        }
        val states = "client ${client.state::class.simpleName}, server ${server.state::class.simpleName}"
        // Hundreds of handshakes in one test: WebAssembly's linear memory is not collected.
        clientHost.close(net.now)
        serverHost.close(net.now)
        client.release()
        server.release()
        return Run(established, states, net.now.raw / MS, sent)
    }

    /** Bytes of the record header, the message header and the body; one is enough where the record is sealed. */
    private fun placesIn(datagram: ByteArray): List<Int> {
        val sealed = datagram[0] !in 20..23 || datagram[4] != 0.toByte()
        if (sealed) return listOf(datagram.size / 2)
        val body = MESSAGE_BODY until datagram.size
        return (listOf(0, 4, 12, 13, 16, 18, 21, 24) + (0..5).map { body.first + it * (body.last - body.first) / 5 })
            .filter { it < datagram.size }
            .distinct()
    }

    private fun check(shape: Shape) {
        if (!engineCryptoAvailable()) return
        if (shape == Shape.Dtls13WithRetry && !bothKeyExchangeGroupsAvailable()) return
        val clean = handshake(shape)
        assertTrue(clean.established, "the undisturbed handshake: ${clean.states}")
        val retried = clean.sent.getValue(Sender.Client).size == RETRIED_CLIENT_DATAGRAMS
        assertEquals(shape == Shape.Dtls13WithRetry, retried && shape != Shape.Dtls12, "the retry is in this handshake")
        val failed = ArrayList<String>()
        var runs = 0
        for (sender in Sender.entries) {
            clean.sent.getValue(sender).forEachIndexed { victim, datagram ->
                for (place in placesIn(datagram)) {
                    for (intact in Fate.Intact.entries) {
                        val damage =
                            Impairment { index, _, _, _ ->
                                if (index != victim) {
                                    Fate.After(0)
                                } else {
                                    Fate.Damaged(intact) {
                                        it[minOf(place, it.size - 1)] =
                                            (it[minOf(place, it.size - 1)].toInt() xor 4).toByte()
                                    }
                                }
                            }
                        val run = handshake(shape, mapOf(sender to damage))
                        runs++
                        val what = "$sender datagram $victim, byte $place, intact $intact"
                        if (!run.established) failed += "$what: ${run.states}"
                        // Where the intact one came too, nothing has to be repeated.
                        if (intact != Fate.Intact.Never) assertEquals(clean.atMillis, run.atMillis, what)
                    }
                }
            }
        }
        assertTrue(failed.isEmpty(), "$shape: ${failed.size} of $runs handshakes ended:\n" + failed.joinToString("\n"))
    }

    @Test
    fun dtls12GoesOnPastADamagedCopyOfAnyDatagram() = check(Shape.Dtls12)

    @Test
    fun aFallBackGoesOnPastADamagedCopyOfAnyDatagram() = check(Shape.OnlyTheClientHas13)

    @Test
    fun dtls13GoesOnPastADamagedCopyOfAnyDatagram() = check(Shape.Dtls13)

    @Test
    fun dtls13WithARetryGoesOnPastADamagedCopyOfAnyDatagram() = check(Shape.Dtls13WithRetry)

    /**
     * Several damaged copies in one handshake: before every datagram of a side with DTLS 1.3, before its first one with DTLS 1.2, where two can
     * cost more than a handshake may. The memory of all that was followed comes back.
     */
    @Test
    fun severalDamagedCopiesCostOneRepetitionAtMostAndNoMemory() {
        if (!engineCryptoAvailable()) return
        val failed = ArrayList<String>()
        for (shape in Shape.entries.filter { it != Shape.Dtls13WithRetry || bothKeyExchangeGroupsAvailable() }) {
            val undisturbed = handshake(shape)
            for (sender in Sender.entries) {
                for (place in listOf(MESSAGE_BODY + 1, MESSAGE_BODY + 20, 90)) {
                    val damage =
                        Impairment { index, _, _, _ ->
                            if (shape == Shape.Dtls12 &&
                                index > 0
                            ) {
                                Fate.After(0)
                            } else {
                                Fate.Damaged(Fate.Intact.AfterTheCopy) { it[minOf(place, it.size - 1)] = 0x55 }
                            }
                        }
                    val memory = Sender.entries.associateWith { LeakTrackingFactory() }
                    val run = handshake(shape, mapOf(sender to damage), memory)
                    val what = "$shape, $sender, byte $place"
                    if (!run.established) failed += "$what: ${run.states}"
                    if (run.established && run.atMillis > undisturbed.atMillis + REPETITION_MILLIS) failed += "$what: ${run.atMillis} ms"
                    for ((side, tracker) in memory) {
                        tracker.assertNoLeaks("$what, memory of $side")
                        tracker.assertPoolDrained("$what, memory of $side")
                    }
                }
            }
        }
        assertTrue(failed.isEmpty(), failed.joinToString("\n"))
    }

    /** Damage as it is: every datagram of both sides has a copy before it with one bit wrong, another one each time. */
    @Test
    fun aDamagedCopyBeforeEveryDatagramOfBothSidesStillConnects() {
        if (!engineCryptoAvailable()) return
        val failed = ArrayList<String>()
        for (shape in Shape.entries.filter { it != Shape.Dtls13WithRetry || bothKeyExchangeGroupsAvailable() }) {
            for (seed in 0 until 20) {
                val random = Random(seed)
                val damage =
                    Impairment { _, _, _, _ ->
                        Fate.Damaged(Fate.Intact.AfterTheCopy) {
                            val bit = random.nextInt(it.size * 8)
                            it[bit / 8] = (it[bit / 8].toInt() xor (1 shl bit % 8)).toByte()
                        }
                    }
                val run = handshake(shape, Sender.entries.associateWith { damage })
                if (!run.established) failed += "$shape, seed $seed: ${run.states} at ${run.atMillis} ms"
            }
        }
        assertTrue(failed.isEmpty(), failed.joinToString("\n"))
    }

    private companion object {
        const val LIMIT_MILLIS = 30_000L

        /** The timer's shortest wait. */
        const val REPETITION_MILLIS = 1000L

        /** Record header 13, message header 12. */
        const val MESSAGE_BODY = 25
        const val RETRIED_CLIENT_DATAGRAMS = 5
    }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalDtlsApi::class)

package com.ditchoom.webrtc.sctp.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.NARROW_SLOTS
import com.ditchoom.datagramsim.run
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.SignatureSupport
import com.ditchoom.buffer.crypto.signatures
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEngine
import com.ditchoom.webrtc.dtls.DtlsMachine
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.dtls.InternalDtlsApi
import com.ditchoom.webrtc.sctp.PayloadProtocolId
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpAssociation
import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpOutput
import com.ditchoom.webrtc.sctp.association.SctpSendOptions
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * Two SCTP associations, each above DTLS, each on its own host over one virtual net: the lower stack of a data channel.
 * Shared by the tests that put that stack on a network.
 */
internal class SctpStackWorld(
    latencyMillis: Long = 10,
    impairment: Impairment = Impairment.Clean,
    sctpConfig: () -> SctpConfig = { SctpConfig(maxPayloadBytes = 1100) },
) {
    val factory = BufferFactory.Default
    val clientKey = PeerKey.v4(5000, 0x0A000101L)
    val serverKey = PeerKey.v4(5001, 0x0A000102L)
    val stream = StreamId(0)
    val net = VirtualDatagramNet(factory, latencyNanos = latencyMillis * MS)

    class Side(
        val sctp: SctpMachine,
        val dtls: DtlsMachine,
        val host: DatagramHost,
        val link: ImpairedLink,
    ) {
        val received = ArrayList<Pair<Int, Nanos>>()
        var aborted = false
    }

    private fun side(
        role: DtlsRole,
        local: PeerKey,
        peer: PeerKey,
        seed: Int,
        impairment: Impairment,
        config: SctpConfig,
    ): Side {
        val sctp = SctpMachine(SctpAssociation(config, Random(seed)), local, peer, PathOverheadBytes(37 + 28))
        val dtlsConfig = DtlsConfig(bufferFactory = factory, maxDatagramSize = 1200, random = Random(seed + 100))
        val dtls = DtlsMachine(DtlsEngine(dtlsConfig), role, local, peer, sctp, factory, 1200)
        val link = ImpairedLink(net, net.link(local), factory, impairment)
        val host = DatagramHost(dtls, factory, NARROW_SLOTS).also { it.add(local, link) }
        return Side(sctp, dtls, host, link)
    }

    val client = side(DtlsRole.Client, clientKey, serverKey, 1, impairment, sctpConfig())
    val server = side(DtlsRole.Server, serverKey, clientKey, 2, impairment, sctpConfig())
    val hosts get() = listOf(client.host, server.host)
    val links get() = listOf(client.link, server.link)
    val sides get() = listOf(client, server)

    fun message(id: Int): PlatformBuffer {
        val buffer = factory.allocate(3000.bytes, ByteOrder.BIG_ENDIAN)
        buffer.writeInt(id)
        for (i in 4 until 3000) buffer.writeByte((id + i).toByte())
        buffer.resetForRead()
        return buffer
    }

    /** Collects what each association delivered, credits it, and checks the content is the message the id says it is. */
    fun collect() {
        for (side in sides) {
            side.sctp.drain { out ->
                when (out) {
                    is SctpOutput.MessageReceived -> {
                        val id = out.payload.readInt()
                        assertEquals(2996, out.payload.remaining())
                        for (i in 4 until 3000) assertEquals((id + i).toByte(), out.payload.readByte(), "message $id byte $i")
                        side.received += id to net.now
                        side.sctp.consumed(out.receipt)
                    }
                    is SctpOutput.Aborted -> side.aborted = true
                    else -> Unit
                }
            }
        }
    }

    fun runUntil(
        limitMillis: Long = 600_000,
        done: () -> Boolean,
    ): Boolean =
        net.run(hosts, limit = Nanos(limitMillis * MS), impaired = links, beforeTurn = { collect() }) {
            collect()
            done()
        }

    fun established() = client.sctp.state == SctpAssociationState.Established && server.sctp.state == SctpAssociationState.Established

    fun send(
        from: Int,
        until: Int,
    ) {
        for (i in from until until) client.sctp.send(SctpSendOptions(stream, PayloadProtocolId.WebRtcBinary), message(i))
    }

    /** The route under both ends now carries [bytes] per datagram, a new epoch for each. */
    fun routeDropsTo(bytes: Int) {
        client.link.inner.changeRoute(bytes)
        server.link.inner.changeRoute(bytes)
    }

    fun describe(): String =
        "at ${net.now.raw / MS} ms: server got ${server.received.size}, client ${client.sctp.state} aborted=${client.aborted}, " +
            "server ${server.sctp.state} aborted=${server.aborted}, refusal=${client.dtls.lastRefusal}"
}

/**
 * True only where the pure-Kotlin DTLS engine runs: buffer-crypto has blocking signatures there. In a browser it has not, and the
 * engine is never built (the browser's own peer connection does DTLS), so the tests of the stack over it end at once there.
 */
internal fun engineCryptoAvailable(): Boolean = CryptoCapabilities.signatures(SignatureScheme.EcdsaP256) is SignatureSupport.Blocking

package com.ditchoom.webrtc.linktrial

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.test.Test
import kotlin.test.assertEquals

/** RFC 5769 section 2.2 sample IPv4 response, produced by the server MACHINE over the link, byte for byte. */
class Rfc5769OverLinkTest {
    private val factory = BufferFactory.Default
    private val requestHex =
        "000100582112a442b7e7a701bc34d686fa87dfae802200105354554e207465737420636c69656e74" +
            "002400046e0001ff80290008932ff9b151263b36000600096576746a3a68367659202020000800149a" +
            "eaa70cbfd8cb56781ef2b5b2d3f249c1b571a280280004e57a3bcf"
    private val ipv4ResponseHex =
        "0101003c2112a442b7e7a701bc34d686fa87dfae8022000b7465737420766563746f7220002000080001a1" +
            "47e112a643000800142b91f599fd9e90c38c7489f92af9ba53f06be7d780280004c07d4c96"

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** The datagram the RFC's client sends, as a machine that sends it once and records what comes back. */
    private class Tap(val me: PeerKey, val to: PeerKey, val bytes: ByteArray, val factory: BufferFactory) : DatagramMachine {
        var received: ByteArray? = null
        var sent = false
        override fun onDatagram(from: PeerKey, on: PeerKey, payload: ReadBuffer, mark: EcnMark, now: Nanos) {
            received = ByteArray(payload.remaining()) { payload.get(payload.position() + it) }
        }
        override fun onPeerRefused(peer: PeerKey, refusal: DatagramRefusal, now: Nanos) {}
        override fun onFlush(out: DatagramOutlet, now: Nanos): Next {
            if (!sent) {
                val b = factory.allocate(bytes.size.bytes)
                b.writeBytes(bytes, 0, bytes.size); b.resetForRead()
                sent = out.put(to, me, b)
            }
            return Next.Idle
        }
    }

    @Test
    fun serverMachineAnswersTheRfcRequestWithTheRfcResponseBytes() {
        val client = TransportAddress(IpAddress.V4(0xC0000201u), 32853u).toPeerKey()
        val server = TransportAddress(IpAddress.V4(0xC6336401u), 3478u).toPeerKey()
        val net = VirtualNet()
        val password = "VOkJxbRl1RmTxUk/WvJxBt"
        val srv = StunServerMachine(server, software = "test vector", integrityKey = {
            factory.allocate(password.length.bytes).also { it.writeText(password); it.resetForRead() }
        }, withFingerprint = true)
        val tap = Tap(client, server, hex(requestHex), factory)
        val sim = Sim(net)
        sim.add(Pump(net.link(client, factory), tap, factory))
        sim.add(Pump(net.link(server, factory), srv, factory))
        sim.runUntil(1_000_000_000L) { tap.received != null }
        val got = tap.received!!
        val want = hex(ipv4ResponseHex)
        assertEquals(want.size, got.size)
        // Same bytes up to and including SOFTWARE's text; the one pad byte after it differs (RFC 5769 pads with 0x20, our
        // builder with 0x00: RFC 8489 §14 allows any pad), and the HMAC covers that byte, so it differs too.
        assertEquals(want.take(35).toList(), got.take(35).toList())
        assertEquals(want.slice(36 until 48).toList(), got.slice(36 until 48).toList()) // XOR-MAPPED-ADDRESS, exact
        // The received message is a good STUN message under the RFC's own password and fingerprint rule.
        val buf = factory.allocate(got.size.bytes)
        buf.writeBytes(got, 0, got.size); buf.resetForRead()
        val msg = (com.ditchoom.webrtc.stun.StunMessage.decode(buf) as com.ditchoom.webrtc.stun.StunDecodeResult.Success).message
        val key = factory.allocate(password.length.bytes).also { it.writeText(password); it.resetForRead() }
        kotlin.test.assertTrue(msg.verifyMessageIntegrity(key))
        kotlin.test.assertTrue(msg.verifyFingerprint())
        // and the RFC's own response bytes verify under the same call (the vector itself is sound on buffer 7)
        val rfc = factory.allocate(want.size.bytes)
        rfc.writeBytes(want, 0, want.size); rfc.resetForRead()
        val rfcMsg = (com.ditchoom.webrtc.stun.StunMessage.decode(rfc) as com.ditchoom.webrtc.stun.StunDecodeResult.Success).message
        val key2 = factory.allocate(password.length.bytes).also { it.writeText(password); it.resetForRead() }
        kotlin.test.assertTrue(rfcMsg.verifyMessageIntegrity(key2))
    }
}

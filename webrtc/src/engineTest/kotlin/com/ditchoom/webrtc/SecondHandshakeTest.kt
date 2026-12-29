package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.arrived
import com.ditchoom.datagramsim.run
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsRole
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import com.ditchoom.webrtc.sctp.datachannel.DataChannelMachine
import com.ditchoom.webrtc.sctp.datachannel.SctpRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A handshake that is given up because the roles have changed, and the one that takes its place under the same certificate. What is still
 * on its way from the first one arrives in the second, which must neither fail of it nor take it for its own.
 */
class SecondHandshakeTest {
    private class End(
        net: VirtualDatagramNet,
        private val local: PeerKey,
        private val peer: PeerKey,
        val memory: LeakTrackingFactory,
        version13: Boolean,
    ) {
        private val dtls = PureKotlinDtls(DtlsConfig(bufferFactory = memory, enableDtls13 = version13))
        private val certificate = dtls.newCertificate()
        val fingerprint = certificate.fingerprint
        val slot =
            SecuredSlot(local, peer, certificate, dtls.config, { SecuredSlot.Agreed.Yes }) { _, role ->
                DataChannelMachine(
                    local,
                    peer,
                    { SctpPathShape(PathAddressFamily.Ipv4, PathOverheadBytes(28)) },
                    if (role == DtlsRole.Client) SctpRole.Client else SctpRole.Server,
                    NoArrivals,
                    SctpConfig(),
                    errorDetection = TransportErrorDetection.CrcOnly,
                )
            }
        val link = ImpairedLink(net, net.link(local), BufferFactory.Default, ONE_HOP)
        val host = DatagramHost(slot, BufferFactory.Default).also { it.add(local, link) }

        /** Every datagram it has sent. */
        val sent = ArrayList<ByteArray>()

        init {
            link.tap = { sent += it }
        }

        fun hears(
            datagrams: List<ByteArray>,
            now: Nanos,
        ) {
            for (d in datagrams) slot.onDatagram(arrived(peer, local, BufferFactory.Default.wrap(d.copyOf())), now)
        }
    }

    private class World(
        version13: Boolean,
    ) {
        val net = VirtualDatagramNet(BufferFactory.Default)
        private val keyA = PeerKey.v4(9, 0xC0000201L)
        private val keyB = PeerKey.v4(9, 0xC0000202L)
        val a = End(net, keyA, keyB, LeakTrackingFactory(), version13)
        val b = End(net, keyB, keyA, LeakTrackingFactory(), version13)

        fun begin(roleOfA: DtlsRole) {
            a.slot.secure(roleOfA, PromisedFingerprints(setOf(b.fingerprint)))
            b.slot.secure(roleOfA.other, PromisedFingerprints(setOf(a.fingerprint)))
        }

        fun until(done: () -> Boolean): Boolean =
            net.run(listOf(a.host, b.host), limit = LIMIT, impaired = listOf(a.link, b.link), done = done)

        fun change(roleOfA: DtlsRole) = listOf(a.slot.changeRole(roleOfA), b.slot.changeRole(roleOfA.other))

        val established get() = listOf(a, b).all { it.slot.channels != null }

        fun release() {
            for (end in listOf(a, b)) {
                end.host.close(net.now)
                end.slot.release(net.now)
                end.memory.assertNoLeaks("an end")
                end.memory.assertPoolDrained("an end")
                end.memory.free()
            }
        }
    }

    /** Whoever holds the slot learns that there will be no channels, and that no peer has closed anything. */
    @Test
    fun aLinkThatIsLostInTheHandshakeIsSaidToBe() {
        for (version13 in listOf(true, false)) {
            val w = World(version13)
            w.begin(DtlsRole.Client)
            assertTrue(w.until { w.a.sent.size == 1 })
            assertEquals(SecuredSlot.Goodbye.None, w.a.slot.goodbye)
            w.a.link.close()
            w.net.run(listOf(w.a.host, w.b.host), limit = Nanos(w.net.now.raw + 100 * MS), impaired = listOf(w.a.link, w.b.link)) { false }
            assertEquals(SecuredSlot.Goodbye.LinkLost, w.a.slot.goodbye)
            assertEquals(null, w.a.slot.channels)
            w.release()
        }
    }

    /** Gives the roles up [times] times, each time when the server has answered, and lets everything of the attempt before arrive again. */
    private fun changed(
        first: DtlsRole,
        times: Int,
        version13: Boolean,
    ) {
        val what = "a is $first at first, $times changes, 1.3: $version13"
        val w = World(version13)
        w.begin(first)
        var role = first
        repeat(times) {
            val (client, server) = if (role == DtlsRole.Client) w.a to w.b else w.b to w.a
            assertTrue(w.until { server.sent.isNotEmpty() }, what)
            assertTrue(!w.a.slot.hasAssociation && !w.b.slot.hasAssociation, what)
            val late = client.sent.toList() to server.sent.toList()
            role = role.other
            assertEquals(List(2) { SecuredSlot.RoleChange.Taken }, w.change(role), what)
            val replay = {
                client.hears(late.second + STRAY_ALERTS, w.net.now)
                server.hears(late.first + STRAY_ALERTS, w.net.now)
            }
            replay()
            client.sent.clear()
            server.sent.clear()
            assertTrue(w.until { server.sent.isNotEmpty() }, "$what: the new client has said hello")
            replay()
            assertTrue(w.until { client.sent.isNotEmpty() }, "$what: the new server has answered")
            replay()
        }
        assertTrue(w.until { w.established }, "$what: ${w.a.slot.stage} ${w.b.slot.stage}")
        assertEquals(List(2) { SecuredSlot.RoleChange.Refused }, w.change(role.other), "$what: now there is an association")
        assertEquals(List(2) { SecuredSlot.RoleChange.Taken }, w.change(role), "$what: which has these roles")
        assertTrue(w.established)
        w.release()
    }

    @Test
    fun theClientBecomesTheServer() = both { changed(DtlsRole.Client, times = 1, it) }

    @Test
    fun theServerBecomesTheClient() = both { changed(DtlsRole.Server, times = 1, it) }

    @Test
    fun twiceInARow() = both { changed(DtlsRole.Client, times = 2, it) }

    private fun both(test: (Boolean) -> Unit) {
        for (version13 in listOf(true, false)) test(version13)
    }

    private companion object {
        val LIMIT = Nanos(20_000 * MS)

        /** Each datagram takes a while, so that a handshake can be stopped between two of them. */
        val ONE_HOP = Impairment { _, _, _, _ -> Fate.After(10 * MS) }

        val DtlsRole.other get() = if (this == DtlsRole.Client) DtlsRole.Server else DtlsRole.Client

        /** Alerts in clear text that nobody has authenticated: handshake_failure, and close_notify. */
        val STRAY_ALERTS =
            listOf(listOf(2, 40), listOf(1, 0)).map { alert ->
                (listOf(21, 254, 253, 0, 0, 0, 0, 0, 0, 0, 9, 0, 2) + alert).map { it.toByte() }.toByteArray()
            }
    }
}

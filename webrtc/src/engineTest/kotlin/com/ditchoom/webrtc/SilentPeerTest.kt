package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.CertificateFingerprint
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.dtls.DtlsRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/** A peer that ICE has reached and that says nothing more: the secured half gives up in its own time and does not wait for ever. */
class SilentPeerTest {
    @Test
    fun aHandshakeWithoutAnAnswerFailsAtItsTimeoutAndNotBefore() {
        val local = PeerKey.v4(9, 0xC0000201L)
        val peer = PeerKey.v4(9, 0xC0000202L)
        val factory = BufferFactory.Default
        val dtls = PureKotlinDtls(DtlsConfig(handshakeTimeout = 5.seconds))
        val slot =
            SecuredSlot(local, peer, dtls.newCertificate(), dtls.config, { SecuredSlot.Agreed.Yes }) { _, _ -> fail("nobody was verified") }
        slot.secure(DtlsRole.Client, PromisedFingerprints(setOf(CertificateFingerprint.ofHex("5a".repeat(32)))))
        val host = DatagramHost(slot, factory)
        host.add(local, VirtualDatagramNet(factory).link(local))

        host.turn(Nanos(0))
        host.turn(Nanos(4_999_999_999))
        assertIs<SecuredSlot.Stage.Running>(slot.stage)
        host.turn(Nanos(5_000_000_000))
        assertEquals(DtlsEnd.Failed.NoAnswer, assertIs<SecuredSlot.Stage.Failed>(slot.stage).reason)
        host.close(Nanos(5_000_000_000))
        slot.release(Nanos(5_000_000_000))
    }
}

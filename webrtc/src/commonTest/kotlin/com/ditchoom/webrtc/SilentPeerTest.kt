package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.crypto.CryptoCapabilities
import com.ditchoom.buffer.crypto.SignatureScheme
import com.ditchoom.buffer.crypto.SignatureSupport
import com.ditchoom.buffer.crypto.signatures
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.dtls.DtlsConfig
import com.ditchoom.webrtc.dtls.DtlsFailureReason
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
        if (CryptoCapabilities.signatures(SignatureScheme.EcdsaP256) !is SignatureSupport.Blocking) return // the browsers' own stack does this
        val local = PeerKey.v4(9, 0xC0000201L)
        val peer = PeerKey.v4(9, 0xC0000202L)
        val factory = BufferFactory.Default
        val dtls = PureKotlinDtls(DtlsConfig(handshakeTimeout = 5.seconds))
        val slot = SecuredSlot(local, peer, dtls.take(), dtls.config) { _, _ -> fail("nobody was verified") }
        slot.secure(DtlsRole.Client, PromisedFingerprint.of(PureKotlinDtls().localFingerprint))
        val host = DatagramHost(slot, factory)
        host.add(local, VirtualDatagramNet(factory).link(local))

        host.turn(Nanos(0))
        host.turn(Nanos(4_999_999_999))
        assertIs<SecuredSlot.Stage.Running>(slot.stage)
        host.turn(Nanos(5_000_000_000))
        assertEquals(DtlsFailureReason.HandshakeTimeout, assertIs<SecuredSlot.Stage.Failed>(slot.stage).reason)
        host.close(Nanos(5_000_000_000))
        slot.release(Nanos(5_000_000_000))
    }
}

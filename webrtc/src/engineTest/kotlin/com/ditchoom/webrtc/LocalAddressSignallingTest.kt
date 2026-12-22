package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.CandidatePrivacy
import com.ditchoom.webrtc.ice.ComponentId
import com.ditchoom.webrtc.ice.Foundation
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceCandidateLine
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceTransport
import com.ditchoom.webrtc.ice.IpFamily
import com.ditchoom.webrtc.ice.MdnsEndpoint
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a signalled candidate line says about the local address behind it (RFC 8828, RFC 8839 section 5.1). */
class LocalAddressSignallingTest {
    private val local = addressOf("10.0.0.1", 4000)
    private val outside = addressOf("10.0.0.200", 61_000)
    private val stun = addressOf("10.0.0.90", 3478)

    @Test
    fun with_names_on_a_server_reflexive_line_hides_the_local_address_it_was_learned_on() =
        runTest {
            val net = testNet()
            net.serve(backgroundScope, StunServerMachine(), BufferFactory.Default, stun)
            val names = MdnsEndpoint(backgroundScope, net.hostAt(local.ip), listOf(IpFamily.V4))
            val pc =
                NativePeerConnection(
                    scope = backgroundScope,
                    network = net,
                    gathering = IceGatheringPolicy { GatherPlan(listOf(local), listOf(stun)) },
                    config = PeerConnectionConfig.Default.withMulticastMdns(names),
                )
            val lines = ArrayList<String>()
            backgroundScope.launch { pc.localIceCandidates.collect { lines += it } }
            // The first request is lost, so the second one goes out through the translation.
            net.net.dropRule = VirtualDatagramNet.DropRule { _, to, index -> index == 0 && to == stun.toPeerKey() }
            pc.setLocalDescription(com.ditchoom.webrtc.sdp.SdpType.Offer, pc.createOffer().sdp)
            delay(1)
            net.net.rebind(local.toPeerKey(), outside.toPeerKey())
            delay(5_000)

            val reflexive = lines.single { " typ srflx " in it }
            assertTrue(" 10.0.0.200 61000 typ srflx raddr 0.0.0.0 rport 0" in reflexive, reflexive)
            assertTrue(lines.none { "10.0.0.1 " in it || ":10.0.0.1:" in it }, "$lines")
        }

    @Test
    fun a_relayed_line_with_its_related_address_hidden_names_the_relay_and_nothing_local() {
        val relay =
            IceCandidate.Relayed(
                address = addressOf("10.0.0.91", 50_000),
                component = ComponentId.Rtp,
                transport = IceTransport.Udp,
                foundation = Foundation("relay"),
                priority = 1,
                relatedAddress = local,
            )
        assertEquals(
            "candidate:relay 1 udp 1 10.0.0.91 50000 typ relay raddr 0.0.0.0 rport 0",
            IceCandidateLine.format(relay, privacy = CandidatePrivacy.RelatedHidden),
        )
    }
}

package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What [webRtc] makes, with its defaults, on the virtual network. */
class WebRtcOverTest {
    private fun TestScope.on(
        net: VirtualIceNetwork,
        ip: String,
        names: HostNames = HostNames.Default,
    ): WebRtc =
        webRtcIn(
            net.hostAt(addressOf(ip, 0).ip),
            backgroundScope,
            { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ip, 0))) } },
        ) { ownStack { hostNames = names } }

    /**
     * We tell addresses, the browser tells names, and nobody answers for them here, as on a phone without the permission for multicast. The
     * browser's checks come to our address. [first] is who offers.
     */
    private fun aBrowserWhoseNamesAreNotFound(
        first: Side,
        groups: VirtualIceNetwork.() -> Unit,
    ) = sessionTest {
        val net = testNet().apply(groups)
        val phone = on(net, ALICE).peerConnection().orFail()
        val browser = on(net, BOB, HostNames.Published).peerConnection().orFail()
        val told = ArrayList<String>()
        val noted = ArrayList<SessionDiagnostic>()
        backgroundScope.launch { phone.diagnostics.collect { noted += it } }
        backgroundScope.launch { for (c in phone.localIceCandidates) browser.addIceCandidate(c).orFail() }
        backgroundScope.launch {
            for (c in browser.localIceCandidates) {
                phone
                    .addIceCandidate(
                        c.also { told += it.toInit().candidate },
                    ).orFail()
            }
        }
        val (offerer, answerer) = if (first == Side.Here) phone to browser else browser to phone
        val chat = offerer.createDataChannel("chat").orFail()
        answerer.setRemoteDescription(offerer.setLocalDescription().orFail()).orFail()
        offerer.setRemoteDescription(answerer.setLocalDescription().orFail()).orFail()
        chat.send("hello").orFail()
        assertEquals("hello", answerer.incomingDataChannels.receive().nextText())
        phone.awaitConnected().orFail()
        assertEquals(0, currentTime, "nothing waited for a name")
        testScheduler.advanceTimeBy(10.seconds)
        assertTrue(told.any { ".local" in it } && told.none { BOB in it }, "the browser told names and nothing else: $told")
        assertEquals(1, noted.count { it is SessionDiagnostic.NameUnresolved }, "$noted")
        assertIs<PeerConnectionState.Connected>(phone.connectionState.value)
    }

    @Test
    fun aBrowserIsReachedWithoutItsNameWhenWeOffer() = aBrowserWhoseNamesAreNotFound(Side.Here) { swallowsGroups = { true } }

    @Test
    fun aBrowserIsReachedWithoutItsNameWhenItOffers() = aBrowserWhoseNamesAreNotFound(Side.Peer) { swallowsGroups = { true } }

    @Test
    fun aBrowserIsReachedWithoutItsNameWhereNoGroupCanBeJoined() =
        aBrowserWhoseNamesAreNotFound(Side.Here) { refusesGroups = { it == addressOf(ALICE, 0).ip } }

    @Test
    fun noGroupIsJoinedAsLongAsNobodyTellsAName() =
        sessionTest {
            val net = testNet()
            val alice = on(net, ALICE).peerConnection().orFail()
            val bob = on(net, BOB).peerConnection().orFail()
            val told = ArrayList<String>()
            backgroundScope.launch {
                for (c in alice.localIceCandidates) {
                    bob
                        .addIceCandidate(
                            c.also { told += it.toInit().candidate },
                        ).orFail()
                }
            }
            backgroundScope.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c).orFail() }
            alice.createDataChannel("chat").orFail()
            bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
            alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()
            alice.awaitConnected().orFail()
            testScheduler.advanceTimeBy(10.seconds)
            assertTrue(told.any { ALICE in it }, "addresses are told by default: $told")
            assertEquals(emptyList(), net.everOpened.filter { it.port.toInt() == 5353 })
        }

    /** With names each side has ends for them beside those of its session. They all go with it, whoever ends it. */
    @Test
    fun whatASessionOpenedIsClosedWithItOnBothSides() =
        sessionTest {
            val net = testNet()
            val alice = on(net, ALICE, HostNames.Published).peerConnection().orFail()
            val bob = on(net, BOB, HostNames.Published).peerConnection().orFail()
            backgroundScope.launch { for (c in alice.localIceCandidates) bob.addIceCandidate(c).orFail() }
            backgroundScope.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c).orFail() }
            val chat = alice.createDataChannel("chat").orFail()
            bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
            alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()
            chat.send("hello").orFail()
            assertEquals("hello", bob.incomingDataChannels.receive().nextText())
            assertTrue(net.openEnds.any { it.port.toInt() == 5353 }, "names have ends of their own: ${net.openEnds}")
            alice.close()
            assertIs<PeerConnectionState.Closed>(bob.connectionState.first { it is PeerConnectionState.Closed })
            testScheduler.advanceTimeBy(5.seconds)
            assertEquals(emptySet(), net.openEnds)
        }
}

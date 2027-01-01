package com.ditchoom.webrtc

import com.ditchoom.datagramsim.TappedIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.getOrElse
import com.ditchoom.webrtc.dtls.DtlsEnd
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpType
import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.sdp.TlsId
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A later description that asks for another DTLS association (RFC 8842 section 3.1) is refused and fails the session. The failure is an
 * end: the association is closed first, as when the session is, then nothing is read from it or written to it, and whoever waits for it
 * is told.
 */
class RefusedRenegotiationTest {
    /** What the peer's description says that the association there is cannot give. */
    private enum class Demand(
        val reason: DtlsEnd.Failed,
    ) {
        OtherFingerprint(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity) {
            override fun of(sdp: String) = sdp.replace(valueOf(sdp, "a=fingerprint:"), "sha-256 " + List(32) { "5A" }.joinToString(":"))
        },
        OtherTlsId(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity) {
            override fun of(sdp: String) = sdp.replace(valueOf(sdp, "a=tls-id:"), TlsId.fresh().value)
        },
        OtherRole(DtlsEnd.Failed.Peer.AnotherAssociation.OtherRoles) {
            /** Bob has been the client: an offer of alice's that is active, or an answer of his that is passive, turns it round. */
            override fun of(sdp: String) =
                sdp.replace("a=setup:actpass", "a=setup:active").let {
                    if (it ==
                        sdp
                    ) {
                        sdp.replace("a=setup:active", "a=setup:passive")
                    } else {
                        it
                    }
                }
        }, ;

        abstract fun of(sdp: String): String
    }

    private enum class Refuser { Answerer, Offerer }

    private suspend fun TestScope.refused(
        demand: Demand,
        refuser: Refuser,
    ) {
        val net = testNet()
        val wires = mapOf(Refuser.Offerer to TappedIceNetwork(net), Refuser.Answerer to TappedIceNetwork(net))
        val p =
            TwoPeers(
                backgroundScope,
                net,
                session(backgroundScope, wires.getValue(Refuser.Offerer), GenerationalGathering(ALICE, 4000)),
                session(backgroundScope, wires.getValue(Refuser.Answerer), GenerationalGathering(BOB, 5000)),
            )
        val heardByAlice = ArrayList<String>()
        val hers = p.connect()
        assertEquals("before", TwoPeers.echo(hers, "before"))
        val his = p.bob.createDataChannel(DataChannelConfig(label = "his")).orFail()
        val alicesAccepting =
            backgroundScope.launch {
                p.alice.incomingDataChannels.receiveAsFlow().collect { c ->
                    c.receiveEach { heardByAlice += it.contentAsString() }
                }
            }
        his.send("before").orFail()
        testScheduler.advanceTimeBy(1_000)
        assertEquals(listOf("before"), heardByAlice)
        heardByAlice.clear()

        val (refusing, channel) =
            when (refuser) {
                Refuser.Answerer -> p.bob to his
                Refuser.Offerer -> p.alice to hers
            }
        val ended = async { channel.receiveEach { } }
        val accepting = if (refuser == Refuser.Answerer) p.accepting else alicesAccepting
        testScheduler.runCurrent()

        val offer =
            p.alice
                .createOffer()
                .orFail()
                .sdp
        p.alice.setLocalDescription(SdpType.Offer, offer).orFail()
        p.bob.setRemoteDescription(SdpType.Offer, if (refuser == Refuser.Answerer) demand.of(offer) else offer).orFail()
        val answer =
            p.bob
                .createAnswer()
                .orFail()
                .sdp
        p.bob.setLocalDescription(SdpType.Answer, answer).orFail()
        if (refuser == Refuser.Offerer) p.alice.setRemoteDescription(SdpType.Answer, demand.of(answer)).orFail()

        val failed = PeerConnectionState.Failed(PeerConnectionFailureReason.Dtls(demand.reason))
        assertEquals(failed, refusing.connectionState.value, "$demand at $refuser")
        val written = wires.getValue(refuser).recordsSent
        val theirs = if (refuser == Refuser.Answerer) hers else his
        val answered = ArrayList<String>()
        backgroundScope.launch { theirs.receiveEach { answered += it.contentAsString() } }
        backgroundScope.launch { theirs.send("after").getOrElse { } }
        val why = PeerConnectionFailureReason.Dtls(demand.reason)
        assertEquals<Failure>(ChannelOver(ChannelEnd.Failed(why)), failureOf("$demand at $refuser") { channel.send("after") })
        assertEquals<Failure>(
            Ended(ConnectionEnd.Failed(why)),
            failureOf { refusing.createDataChannel(DataChannelConfig(label = "another")) },
        )
        assertEquals<ChannelEnd>(ChannelEnd.Failed(why), ended.await(), "$demand at $refuser: receiving says why, too")
        testScheduler.runCurrent()
        assertTrue(ended.isCompleted, "$demand at $refuser: its channel is over")
        assertTrue(accepting.isCompleted, "$demand at $refuser: no channel comes any more")
        val other = if (refuser == Refuser.Answerer) p.alice else p.bob
        assertEquals(PeerConnectionState.Closed(Side.Peer), other.connectionState.value, "$demand at $refuser: the other one is told")
        delay(60_000)
        assertEquals(written, wires.getValue(refuser).recordsSent, "$demand at $refuser: nothing is written to the association")
        assertEquals(emptyList(), answered + heardByAlice, "$demand at $refuser: nothing is read from it")
        assertEquals(failed, refusing.connectionState.value, "$demand at $refuser")
        p.alice.close()
        p.bob.close()
    }

    @Test
    fun theAnswererEndsTheAssociation() = everyDemand(Refuser.Answerer)

    @Test
    fun theOffererEndsTheAssociation() = everyDemand(Refuser.Offerer)

    /**
     * The other one hears nothing of the goodbye and goes on sending. That is no reason to wait longer than for any goodbye, and neither is
     * another description, which is refused and changes nothing.
     */
    @Test
    fun theEndIsBoundedWhateverThePeerDoes() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            val hers = p.connect()
            val offer =
                p.alice
                    .createOffer()
                    .orFail()
                    .sdp
            p.alice.setLocalDescription(SdpType.Offer, offer).orFail()
            p.net.net.dropRule = VirtualDatagramNet.DropRule { _, to, _ -> to == addressOf(ALICE, 4000).toPeerKey() }
            val talking =
                backgroundScope.launch {
                    while (true) {
                        hers.send("still here").getOrElse { return@launch }
                        delay(100)
                    }
                }
            p.bob.setRemoteDescription(SdpType.Offer, Demand.OtherFingerprint.of(offer)).orFail()
            val before = p.bob.connectionState.value
            val began = currentTime
            val applied =
                async {
                    p.bob
                        .setLocalDescription(
                            SdpType.Answer,
                            p.bob
                                .createAnswer()
                                .orFail()
                                .sdp,
                        ).orFail()
                    currentTime - began
                }
            delay(1_000)
            assertEquals(before, p.bob.connectionState.value)
            val ends = p.net.everOpened.size
            for (again in listOf(offer, Demand.OtherTlsId.of(offer))) {
                val error = wrongStateOf { p.bob.setRemoteDescription(SdpType.Offer, again) }
                assertEquals(JsepError.AssociationEnding, error)
            }
            wrongStateOf { p.bob.createOffer() }
            assertEquals(before, p.bob.connectionState.value)
            assertEquals(SignalingState.Stable, p.bob.negotiation.value.state)
            assertEquals(ends, p.net.everOpened.size)
            assertEquals(PeerConnectionConfig.Default.gracefulShutdownTimeout.inWholeMilliseconds, applied.await())
            assertEquals(
                PeerConnectionState.Failed(PeerConnectionFailureReason.Dtls(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity)),
                p.bob.connectionState.value,
            )
            talking.cancel()
            p.alice.close()
            p.bob.close()
        }

    /** Closing does not wait for the end of a refused association first. */
    @Test
    fun aCloseInTheMiddleIsBoundedToo() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet())
            p.connect()
            val offer =
                p.alice
                    .createOffer()
                    .orFail()
                    .sdp
            p.alice.setLocalDescription(SdpType.Offer, offer).orFail()
            p.net.net.dropRule = VirtualDatagramNet.DropRule { _, to, _ -> to == addressOf(ALICE, 4000).toPeerKey() }
            p.bob.setRemoteDescription(SdpType.Offer, Demand.OtherFingerprint.of(offer)).orFail()
            val began = currentTime
            val applied =
                async {
                    p.bob
                        .setLocalDescription(
                            SdpType.Answer,
                            p.bob
                                .createAnswer()
                                .orFail()
                                .sdp,
                        ).orFail()
                }
            delay(500)
            p.bob.close()
            applied.await()
            assertEquals(PeerConnectionConfig.Default.gracefulShutdownTimeout.inWholeMilliseconds, currentTime - began)
            // The refusal came first, and the first end stands.
            val refused = PeerConnectionFailureReason.Dtls(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity)
            assertEquals(PeerConnectionState.Failed(refused), p.bob.connectionState.value)
            p.alice.close()
        }

    /** Between a provisional answer and the final one there is no data channel yet, and what waits for one is told as well. */
    @Test
    fun whatWaitsForTheFirstChannelIsTold() =
        sessionTest {
            val net = testNet()
            val alice = session(backgroundScope, net, hostAt(ALICE, 4000))
            val bob = session(backgroundScope, net, hostAt(BOB, 5000))
            val pending = alice.createDataChannel(DataChannelConfig(label = "early")).orFail()
            val sent = async { failureOf { pending.send("early") } }
            val none = async { alice.incomingDataChannels.toList() }
            alice.offerTo(bob)
            val answer = bob.createAnswer().orFail().sdp
            alice.setRemoteDescription(SdpType.PrAnswer, answer).orFail()
            alice.setRemoteDescription(SdpType.Answer, Demand.OtherFingerprint.of(answer)).orFail()
            testScheduler.runCurrent()
            assertEquals(
                PeerConnectionState.Failed(PeerConnectionFailureReason.Dtls(DtlsEnd.Failed.Peer.AnotherAssociation.OtherIdentity)),
                alice.connectionState.value,
            )
            assertTrue(sent.isCompleted && none.isCompleted)
            alice.close()
            bob.close()
        }

    private fun everyDemand(refuser: Refuser) =
        sessionTest {
            for (demand in Demand.entries) refused(demand, refuser)
        }
}

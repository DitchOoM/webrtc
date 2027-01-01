package com.ditchoom.webrtc

import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.ice.CandidateDiscardReason
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import com.ditchoom.webrtc.sctp.datachannel.MessageRefusedReason
import com.ditchoom.webrtc.sdp.JsepError
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SignalingState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What a connection of ours and a browser's have in common is made in [BrowserPeerConnection], and shown here with a browser that does as it is
 * told. That a real one does what this one does is the browser tests' to show.
 */
class BrowserPeerConnectionTest {
    private class FakeChannel(
        override val config: DataChannelConfig = DataChannelConfig(),
    ) : BrowserChannel {
        lateinit var events: BrowserChannelEvents
        override var id = -1
        override var readyState = "connecting"
        override var bufferedAmount = 0.0
        var threshold = 0.0
        val sent = ArrayList<String>()
        var refuses: BrowserAnswer.Refused? = null

        override fun tellWhenBufferedAmountIs(threshold: Double) {
            this.threshold = threshold
        }

        override fun listen(events: BrowserChannelEvents) {
            this.events = events
        }

        override fun send(text: String): BrowserAnswer {
            refuses?.let { return it }
            sent += text
            bufferedAmount += text.length
            return BrowserAnswer.Done()
        }

        override fun send(bytes: ReadBuffer): BrowserAnswer = send("binary ${bytes.remaining()}")

        override fun close() {
            readyState = "closing"
        }

        fun open() {
            id = 0
            readyState = "open"
            events.onOpen()
        }

        /** The browser has sent all but [left]. */
        fun drainTo(left: Double) {
            val told = bufferedAmount > threshold && left <= threshold
            bufferedAmount = left
            if (told) events.onBufferedAmountLow()
        }
    }

    private class FakePeer : BrowserPeer {
        lateinit var events: BrowserPeerEvents
        override var signalingState = "stable"
        override var sctpState = ""
        override var maxMessageSize = 0.0
        val texts = HashMap<String, BrowserText>()
        val calls = ArrayList<String>()
        val channels = ArrayList<FakeChannel>()
        var answer: BrowserAnswer = BrowserAnswer.Done("v=0")

        override fun description(getter: String): BrowserText = texts[getter] ?: BrowserText.None

        override fun listen(events: BrowserPeerEvents) {
            this.events = events
        }

        private fun call(name: String): BrowserAnswer = answer.also { calls += name }

        override suspend fun createOffer() = call("createOffer")

        override suspend fun createAnswer() = call("createAnswer")

        override suspend fun setLocalDescription() = call("setLocalDescription")

        override suspend fun setLocalDescription(
            type: String,
            sdp: String,
        ) = call("setLocalDescription $type")

        override suspend fun setRemoteDescription(
            type: String,
            sdp: String,
        ) = call("setRemoteDescription $type")

        override suspend fun addIceCandidate(
            line: String,
            mid: String,
            index: Int,
            ufrag: String,
        ) = call("addIceCandidate [$line] mid=$mid index=$index ufrag=$ufrag")

        override fun createDataChannel(config: DataChannelConfig): BrowserChannel = FakeChannel(config).also { channels += it }

        override fun restartIce() {
            calls += "restartIce"
        }

        override fun close() {
            calls += "close"
        }
    }

    private class World(
        val peer: FakePeer,
        val pc: BrowserPeerConnection,
        val scope: CoroutineScope,
    ) {
        suspend fun openChannel(): Pair<DataChannel, FakeChannel> {
            val channel = pc.createDataChannel(DataChannelConfig(label = "chat")).orFail()
            return channel to peer.channels.last().also { it.open() }
        }
    }

    private fun TestScope.world(): World {
        val scope = backgroundScope + Job(backgroundScope.coroutineContext.job)
        val peer = FakePeer()
        return World(peer, browserSession(scope, peer), scope)
    }

    @Test
    fun itsErrorsAreThisLibrarys() =
        sessionTest {
            val w = world()
            w.peer.answer = BrowserAnswer.Refused("InvalidStateError", "not now")
            assertIs<JsepError.InvalidTransition>(wrongStateOf { w.pc.createAnswer() })
            assertEquals(SignalingState.Stable, refusingStateOf { w.pc.setRemoteDescription(Description.Answer("x")) })
            w.peer.answer = BrowserAnswer.Refused("InvalidModificationError", "changed")
            assertEquals<JsepError>(JsepError.NotOurDescription, wrongStateOf { w.pc.setLocalDescription(Description.Offer("x")) })
            for ((name, error) in listOf("OperationError" to BrowserError.Operation, "SomethingNew" to BrowserError.Other)) {
                w.peer.answer = BrowserAnswer.Refused(name, "")
                assertEquals<Failure>(BrowserRefused(error), failureOf { w.pc.createOffer() })
                assertEquals<SdpRejectReason>(
                    SdpRejectReason.RefusedByBrowser,
                    unusableOf { w.pc.setRemoteDescription(Description.Offer("x")) },
                )
                // A browser's refusal of a candidate is not the caller's matter: the line is unread, and the call is done.
                w.pc.addIceCandidate(IceTrickle.EndOfCandidates(CandidateGeneration.Untagged)).orFail()
                assertEquals(
                    SessionDiagnostic.RemoteCandidateDiscarded("", CandidateDiscardReason.RefusedByBrowser),
                    w.pc.diagnostics.replayCache
                        .last(),
                )
            }
        }

    /** A browser hands out whatever it has gathered, a generation before this one's too. */
    @Test
    fun aGatheredDescriptionHasTheCandidatesOfItsOwnGeneration() =
        sessionTest {
            val w = world()
            val sdp = "v=0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=mid:0\r\na=ice-ufrag:new\r\na=candidate:1\r\n"
            w.peer.texts["localDescription"] = BrowserText.Of("offer", sdp)
            w.peer.events.onIceCandidate("candidate:0", "0", 0, "old")
            w.peer.events.onIceCandidate("", "0", 0, "old")
            w.peer.events.onIceCandidate("candidate:1", "0", 0, "new")
            w.peer.events.onIceCandidate("candidate:2", "0", 0, "new")
            w.peer.events.onIceCandidate("", "0", 0, "new")
            val offer = assertIs<GatheredDescription.Complete>(w.pc.setLocalDescriptionWithCandidates().orFail()).description
            assertEquals(sdp + "a=candidate:2\r\na=end-of-candidates\r\n", offer.sdp)
        }

    /** The browser's word for a path that has stopped working, which is not lost yet. */
    @Test
    fun aBrowserThatHearsNothingSaysThatThePeerDoesNotAnswer() =
        sessionTest {
            val w = world()
            w.peer.events.onConnectionState("connected")
            w.peer.events.onConnectionState("disconnected")
            val state = assertIs<PeerConnectionState.NotAnswering>(w.pc.connectionState.value)
            assertEquals<SelectedPath>(SelectedPath.Opaque, state.path)
            w.peer.events.onConnectionState("connected")
            assertEquals<PeerConnectionState>(PeerConnectionState.Connected(SelectedPath.Opaque), w.pc.connectionState.value)
        }

    /** A browser leaves it at "failed" for ever. */
    @Test
    fun aPathThatStaysLostEndsTheConnectionAndOneThatComesBackDoesNot() =
        sessionTest {
            val w = world()
            val (channel, _) = w.openChannel()
            val why = PeerConnectionFailureReason.BrowserFailed
            w.peer.events.onConnectionState("connected")
            w.peer.events.onConnectionState("failed")
            assertEquals<PeerConnectionState>(PeerConnectionState.Lost(why), w.pc.connectionState.value)
            testScheduler.advanceTimeBy(119.seconds)
            w.peer.events.onConnectionState("connecting")
            w.peer.events.onConnectionState("connected")
            testScheduler.advanceTimeBy(60.seconds)
            channel.send("still there").orFail()
            w.peer.events.onConnectionState("failed")
            testScheduler.advanceTimeBy(121.seconds)
            assertEquals<PeerConnectionState>(PeerConnectionState.Failed(why), w.pc.connectionState.value)
            assertTrue(
                w.pc.incomingDataChannels
                    .receiveCatching()
                    .isClosed,
            )
            w.peer.channels
                .single()
                .events
                .onClose()
            assertEquals<ChannelEnd>(ChannelEnd.Failed(why), channel.receiveEach { })
        }

    @Test
    fun itsEndIsToldAsOurs() =
        sessionTest {
            val w = world()
            val (channel, _) = w.openChannel()
            val receiving = async { channel.receiveEach { } }
            testScheduler.runCurrent()
            w.pc.close()
            assertEquals<PeerConnectionState>(PeerConnectionState.Closed(Side.Here), w.pc.connectionState.value)
            assertEquals<Negotiation>(Negotiation.Closed, w.pc.negotiation.value)
            w.peer.channels
                .single()
                .events
                .onClose()
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), receiving.await())
            for (call in listOf<suspend () -> Outcome<*, Failure>>(
                { w.pc.createOffer() },
                { w.pc.createDataChannel() },
                { w.pc.rollback() },
            )) {
                assertEquals<Failure>(Ended(ConnectionEnd.Closed(Side.Here)), failureOf { call() })
            }
            w.pc.close()
            assertEquals(listOf("close"), w.peer.calls)
            assertEquals(emptyList(), w.pc.localIceCandidates.toList())
        }

    /** The browser has no event for it: the association is closed under a channel, and nothing has failed. */
    @Test
    fun thePeersCloseIsToldByTheAssociation() =
        sessionTest {
            val w = world()
            val (channel, browsers) = w.openChannel()
            browsers.events.onMessage(DataChannelPayload.Text("half a file"))
            w.peer.sctpState = "closed"
            browsers.events.onClose()
            val got = ArrayList<String>()
            assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Peer), channel.receiveEach { got += it.contentAsString() })
            assertEquals(listOf("half a file"), got)
            assertEquals<PeerConnectionState>(PeerConnectionState.Closed(Side.Peer), w.pc.connectionState.value)
            assertEquals(listOf("close"), w.peer.calls, "and the browser's half is given back")
        }

    /** A reader waits, a message comes, and the reader is cancelled before it runs. */
    @Test
    fun aCancelledReaderLeavesTheMessageToTheNextOne() =
        sessionTest {
            val w = world()
            val (channel, browsers) = w.openChannel()
            val got = ArrayList<String>()
            val reader = launch { channel.receiveEach { got += it.contentAsString() } }
            testScheduler.runCurrent()
            browsers.events.onMessage(DataChannelPayload.Text("1"))
            reader.cancel()
            testScheduler.runCurrent()
            assertEquals(emptyList(), got)
            browsers.events.onMessage(DataChannelPayload.Text("2"))
            backgroundScope.launch { channel.receiveEach { got += it.contentAsString() } }
            testScheduler.runCurrent()
            assertEquals(listOf("1", "2"), got)
        }

    /** The peer had closed the channel after everything it sent, and we gave some of that back unread. */
    @Test
    fun whatWeGaveBackUnreadWasNotAll() =
        sessionTest {
            for (leave in listOf<suspend (World) -> Unit>({ it.pc.close() }, { it.scope.cancel() })) {
                val memory = LeakTrackingFactory().also { coroutineContext.held.counted(it, "browser's") }
                val w = world()
                val (channel, browsers) = w.openChannel()
                browsers.events.onMessage(DataChannelPayload.Binary(memory.allocate(16.bytes, ByteOrder.BIG_ENDIAN)))
                browsers.events.onClose()
                w.peer.sctpState = "closed"
                assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), channel.awaitClosed())
                w
                    .openChannel()
                    .second.events
                    .onClose()
                assertEquals<PeerConnectionState>(PeerConnectionState.Closed(Side.Peer), w.pc.connectionState.value)
                assertEquals(1, memory.outstandingChunks)
                leave(w)
                assertEquals(0, memory.outstandingChunks)
                assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Here), channel.receiveEach { fail("handed over") })
            }
        }

    @Test
    fun aChannelThePeerClosesEndsInOrderAndTheConnectionGoesOn() =
        sessionTest {
            val w = world()
            w.peer.events.onConnectionState("connected")
            w.peer.sctpState = "connected"
            w.peer.events.onDataChannel(FakeChannel(DataChannelConfig(label = "theirs", protocol = "v1")).also { it.readyState = "open" })
            val channel = w.pc.incomingDataChannels.receive()
            assertEquals("theirs" to "v1", channel.config.label to channel.config.protocol)
            assertEquals<DataChannelState>(DataChannelState.Open(StreamId(0)), channel.state.value)
            val (_, browsers) = w.openChannel()
            val ours = w.pc.createDataChannel().orFail()
            w.peer.channels
                .last()
                .open()
            w.peer.channels
                .last()
                .events
                .onClose()
            assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), ours.receiveEach { })
            assertEquals<DataChannelState>(DataChannelState.Closed(ChannelEnd.Closed(Side.Peer)), ours.state.value)
            assertTrue(browsers.readyState == "open")
            assertIs<PeerConnectionState.Connected>(w.pc.connectionState.value)
        }

    @Test
    fun aSendWaitsForRoomAndACancelledOneIsNotSent() =
        sessionTest {
            val w = world()
            val (channel, browsers) = w.openChannel()
            repeat(3) { channel.send("m".repeat(500_000)).orFail() }
            val waiting = launch { channel.send("given up").orFail() }
            val patient = async { channel.send("patient") }
            testScheduler.runCurrent()
            assertEquals(3, browsers.sent.size)
            waiting.cancel()
            browsers.drainTo(600_000.0)
            testScheduler.runCurrent()
            assertEquals(3, browsers.sent.size, "above the low mark there is no room yet")
            browsers.drainTo(500_000.0)
            patient.await()
            assertEquals("patient", browsers.sent.last())
            assertEquals(4, browsers.sent.size)
            val low = async { channel.awaitBufferedAmountLow().orFail() }
            testScheduler.runCurrent()
            assertTrue(low.isActive)
            browsers.drainTo(0.0)
            low.await()
            assertEquals(0, channel.bufferedAmount.value.bytes)
        }

    @Test
    fun aMessageThePeerDoesNotTakeIsRefusedHere() =
        sessionTest {
            val w = world()
            w.peer.maxMessageSize = 10.0
            w.pc.setRemoteDescription(Description.Offer("x")).orFail()
            val (channel, browsers) = w.openChannel()
            val expected = MessageTooLarge(MessageRefusedReason.ExceedsAdvertisedLimit(11, 10))
            assertEquals<Failure>(expected, failureOf { channel.send("12345678901") })
            channel.send("1234567890").orFail()
            assertEquals(1, browsers.sent.size)
        }

    @Test
    fun aSendOnAFailedConnectionThrowsAndWorksAgainWhenItIsBack() =
        sessionTest {
            val w = world()
            val waiting = w.pc.createDataChannel().orFail()
            val early = async { failureOf { waiting.send("early") } }
            testScheduler.runCurrent()
            w.peer.events.onConnectionState("failed")
            val failed = PathLost(PeerConnectionFailureReason.BrowserFailed)
            assertEquals<Failure>(failed, early.await())
            w.peer.events.onConnectionState("connected")
            w.peer.channels
                .single()
                .open()
            waiting.send("again").orFail()
            assertEquals(
                listOf("again"),
                w.peer.channels
                    .single()
                    .sent,
            )
        }

    /** Some browsers end a generation with an empty candidate, others say only that gathering is complete. Either way it is told once. */
    @Test
    fun theEndOfCandidatesIsToldOnceWhateverTheBrowserSays() =
        sessionTest {
            val generation = CandidateGeneration.Tagged(Ufrag("abcd"))
            for (saysSo in listOf(true, false)) {
                val w = world()
                w.peer.events.onIceCandidate("candidate:1 1 udp 1 10.0.0.1 9 typ host", "0", 0, "abcd")
                if (saysSo) w.peer.events.onIceCandidate("", "0", 0, "abcd")
                w.peer.events.onGatheringComplete()
                w.peer.events.onGatheringComplete()
                assertIs<IceTrickle.Candidate>(w.pc.localIceCandidates.receive())
                assertEquals<IceTrickle>(IceTrickle.EndOfCandidates(generation), w.pc.localIceCandidates.receive())
                assertTrue(w.pc.localIceCandidates.isEmpty)
            }
        }

    @Test
    fun itLivesInItsScope() =
        sessionTest {
            val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
            val peer = FakePeer()
            val pc = browserSession(scope, peer)
            scope.cancel()
            testScheduler.runCurrent()
            assertEquals<PeerConnectionState>(PeerConnectionState.Closed(Side.Here), pc.connectionState.value)
            assertEquals(listOf("close"), peer.calls)
        }

    @Test
    fun aClosedConnectionLeavesItsScopeFree() =
        sessionTest {
            val job = Job(coroutineContext.job)
            val pc = browserSession(CoroutineScope(coroutineContext + job), FakePeer())
            pc.close()
            job.complete()
            job.join()
        }
}

package com.ditchoom.webrtc.samples

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.webrtc.ChannelEnd
import com.ditchoom.webrtc.HostNames
import com.ditchoom.webrtc.PeerConnection
import com.ditchoom.webrtc.ReceivedMessage
import com.ditchoom.webrtc.ReceivedOne
import com.ditchoom.webrtc.Side
import com.ditchoom.webrtc.WebRtc
import com.ditchoom.webrtc.WebRtcSupport
import com.ditchoom.webrtc.createDataChannel
import com.ditchoom.webrtc.receiveOne
import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.webRtc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The programs, over this machine's own sockets. The watchdog only ends a program that hangs. */
class ProgramsTest {
    private fun with(program: suspend CoroutineScope.(WebRtc) -> Unit) =
        runBlocking {
            withTimeout(60.seconds) {
                val support = webRtc(this) { ownStack { hostNames = HostNames.ResolvedOnly } }
                val webRtc = assertIs<WebRtcSupport.Available>(support).webRtc
                program(webRtc)
                webRtc.close()
            }
        }

    @Test
    fun twoPeersSayHello() =
        with { webRtc ->
            val heard = ArrayList<String>()
            coroutineScope { helloPeers(this, webRtc) { heard += it } }
            assertEquals(listOf("Message(value=hello, too)"), heard)
        }

    @Test
    fun bothSidesOfferAtOnce() =
        with { webRtc ->
            val page = this + Job(coroutineContext.job)
            val (here, there) = Signaling.pair()
            val alice = webRtc.peerConnection().orFail()
            val bob = webRtc.peerConnection().orFail()
            PerfectNegotiation(alice, here, polite = true, page)
            PerfectNegotiation(bob, there, polite = false, page)
            val fromAlice = alice.createDataChannel("from alice").orFail()
            val fromBob = bob.createDataChannel("from bob").orFail()
            fromAlice.send("a").orFail()
            fromBob.send("b").orFail()
            assertEquals(
                "from bob",
                alice.incomingDataChannels
                    .receive()
                    .config.label,
            )
            assertEquals(
                "from alice",
                bob.incomingDataChannels
                    .receive()
                    .config.label,
            )
            page.cancel()
        }

    /** The way is looked for a second time under the open channel, by the same exchange. */
    @Test
    fun aCallThatStaysTakesItsChannelToAnotherWay() =
        with { webRtc ->
            val page = this + Job(coroutineContext.job)
            val (here, there) = Signaling.pair()
            page.launch { EchoServer(webRtc).serve(there) }
            val call = callAndStay(page, webRtc, here).orFail()
            for (question in listOf("first", "second")) {
                call.chat.send(question).orFail()
                assertEquals<ReceivedOne<String?>>(
                    ReceivedOne.Message("echo: $question"),
                    call.chat.receiveOne { (it as? ReceivedMessage.Text)?.text },
                )
                val before = call.pc.negotiation.value
                call.pc.restartIce()
                call.pc.negotiation.first { it !== before && it.state == SignalingState.Stable }
            }
            call.pc.close()
            page.cancel()
        }

    /** The peer's last words are under way while the application hangs up. They end nothing of the page. */
    @Test
    fun whatThePeerSaysAfterTheCallIsOverHarmsNobody() =
        with { webRtc ->
            val other = webRtc.peerConnection().orFail()
            other.createDataChannel("chat")
            val offer = other.setLocalDescription().orFail()
            val candidate = other.localIceCandidates.receive()
            val calls =
                listOf<suspend (CoroutineScope, Signaling) -> PeerConnection>(
                    { page, here -> callAndStay(page, webRtc, here).orFail().pc },
                    { page, here -> webRtc.peerConnection().also { PerfectNegotiation(it.orFail(), here, polite = true, page) }.orFail() },
                )
            for (call in calls) {
                val page = this + Job(coroutineContext.job)
                // Each send ends when the one before it was heard.
                val wire = Channel<String>()
                val pc = call(page, Signaling(Channel(Channel.UNLIMITED), wire))
                pc.close()
                val there = Signaling(wire, Channel())
                there.send(candidate)
                there.send(offer)
                there.send(candidate)
                page.cancel()
            }
            other.close()
        }

    @Test
    fun aServerAnswersManyClients() =
        with { webRtc ->
            val server = EchoServer(webRtc)
            val answers =
                (1..CLIENTS)
                    .map { n ->
                        async {
                            val (here, there) = Signaling.pair()
                            launch { server.serve(there) }
                            ask(webRtc.peerConnection().orFail(), here, "client $n")
                        }
                    }.awaitAll()
            assertEquals((1..CLIENTS).map { "echo: client $it" }, answers)
        }

    /** It says nothing, as a phone that is switched off. Nobody closes anything on this side, and the server's code comes to its end. */
    @Test
    fun aClientThatDisappearsEndsItsPartOfTheServer() =
        runBlocking {
            withTimeout(60.seconds) {
                fun make(scope: CoroutineScope): WebRtc {
                    val support =
                        webRtc(scope) {
                            lostPathPatience = 1.seconds
                            ownStack {
                                hostNames = HostNames.ResolvedOnly
                                gracefulShutdownTimeout = Duration.ZERO
                                ice {
                                    consentInterval = 200.milliseconds
                                    consentTimeout = 2.seconds
                                }
                            }
                        }
                    return assertIs<WebRtcSupport.Available>(support).webRtc
                }
                val server = make(this)
                val (here, there) = Signaling.pair()
                val serving = launch { EchoServer(server).serve(there) }
                val client = this + Job(coroutineContext.job)
                val pc = make(client).peerConnection().orFail()
                val channel = pc.createDataChannel("question").orFail()
                client.launch { for (candidate in pc.localIceCandidates) here.send(candidate) }
                client.launch {
                    here.receiveEach { signal ->
                        when (signal) {
                            is Signal.Describe -> pc.setRemoteDescription(signal.description).orFail()
                            is Signal.Trickle -> pc.addIceCandidate(signal.candidate).orFail()
                            is Signal.Unreadable -> fail("the peer sent something unreadable: ${signal.why}")
                        }
                    }
                }
                here.send(pc.setLocalDescription().orFail())
                channel.send("hello").orFail()
                client.cancel()
                serving.join()
                server.close()
            }
        }

    /** One question and its answer; hanging up is what ends the server's side. */
    private suspend fun ask(
        pc: PeerConnection,
        signaling: Signaling,
        question: String,
    ): String =
        coroutineScope {
            launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }
            val signals =
                launch {
                    signaling.receiveEach { signal ->
                        when (signal) {
                            is Signal.Describe -> pc.setRemoteDescription(signal.description).orFail()
                            is Signal.Trickle -> pc.addIceCandidate(signal.candidate).orFail()
                            is Signal.Unreadable -> fail("the peer sent something unreadable: ${signal.why}")
                        }
                    }
                }
            val channel = pc.createDataChannel("question").orFail()
            signaling.send(pc.setLocalDescription().orFail())
            channel.send(question).orFail()
            var answer = ""
            val end =
                channel.receiveEach { message ->
                    if (message is ReceivedMessage.Text) answer = message.text
                    channel.close()
                }
            assertEquals(ChannelEnd.Closed(Side.Here), end)
            pc.close()
            signals.cancel()
            answer
        }

    @Test
    fun aFileArrivesWholeAndACutOneIsNotTakenForWhole() =
        with { webRtc ->
            val alice = webRtc.peerConnection().orFail()
            val bob = webRtc.peerConnection().orFail()
            coroutineScope {
                launch { for (candidate in alice.localIceCandidates) bob.addIceCandidate(candidate).orFail() }
                launch { for (candidate in bob.localIceCandidates) alice.addIceCandidate(candidate).orFail() }
                val left = ArrayList<Long>()
                val sending = async { sendFile(alice, "whole", FILE, chunks()) { left += it } }
                bob.setRemoteDescription(alice.setLocalDescription().orFail()).orFail()
                alice.setRemoteDescription(bob.setLocalDescription().orFail()).orFail()

                var written = 0L
                assertIs<FileOutcome.Complete>(receiveFile(bob.incomingDataChannels.receive()) { written += it.remaining })
                assertEquals(FILE, written)
                assertIs<FileOutcome.Complete>(sending.await())
                assertEquals((FILE / CHUNK).toInt(), left.size)

                // A sender that gives up closes its channel in order, and what it sent has arrived.
                val givenUp = async { sendFile(alice, "given up", FILE, listOf(chunks().next()).iterator()) {} }
                val half = assertIs<FileOutcome.Broken>(receiveFile(bob.incomingDataChannels.receive()) {})
                assertEquals<ChannelEnd>(ChannelEnd.Closed(Side.Peer), half.end)
                assertEquals(CHUNK.toLong(), half.bytes)
                givenUp.await()

                val cut = alice.createDataChannel("cut").orFail()
                cut.send("$FILE").orFail()
                cut.send(chunks().next()).orFail()
                val broken = assertIs<FileOutcome.Broken>(receiveFile(bob.incomingDataChannels.receive()) { launch { alice.close() } })
                assertEquals<ChannelEnd>(ChannelEnd.ConnectionEnded(Side.Peer), broken.end)
                bob.close()
            }
        }

    /** One buffer again and again, as a program that reads a file has it. */
    private fun chunks(): Iterator<ReadBuffer> {
        val buffer = BufferFactory.Default.allocate(CHUNK.bytes, ByteOrder.BIG_ENDIAN)
        repeat(CHUNK) { buffer.writeByte(1) }
        buffer.resetForRead()
        return generateSequence { buffer.also { it.position(0) } }.take((FILE / CHUNK).toInt()).iterator()
    }

    private companion object {
        const val CLIENTS = 10
        const val CHUNK = 64 * 1024
        const val FILE = 8L * 1024 * 1024
    }
}

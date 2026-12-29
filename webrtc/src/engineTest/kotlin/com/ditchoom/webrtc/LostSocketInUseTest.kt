@file:OptIn(InternalLinkLoopApi::class)

package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.wrapping
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The socket of the only pair in use dies. The side that had it says so at once and names it, and a restart carries the same channels on: DTLS
 * and SCTP are not told of it. The times are of the virtual clock, 25 ms from one side to the other.
 */
class LostSocketInUseTest {
    private val latency = 25.milliseconds

    private fun gone(end: TransportAddress) = PeerConnectionFailureReason.Ice(IceFailureReason.LocalEndLost(end))

    private fun TestScope.statesOf(pc: PeerConnection): List<PeerConnectionState> =
        ArrayList<PeerConnectionState>().also { seen -> backgroundScope.launch { pc.connectionState.collect { seen += it } } }

    /** An application that carries out a restart as soon as [pc] says that its path is lost. */
    private fun TestScope.mends(
        p: TwoPeers,
        pc: NativePeerConnection,
    ) = backgroundScope.launch {
        pc.connectionState.first { it is PeerConnectionState.Lost }
        pc.restartIce()
        p.negotiate(pc, if (pc === p.alice) p.bob else p.alice)
    }

    private suspend fun TestScope.lost(
        pc: PeerConnection,
        end: TransportAddress,
        what: String,
    ) {
        val at = currentTime
        val lost = pc.connectionState.first { it is PeerConnectionState.Lost } as PeerConnectionState.Lost
        assertEquals(0, currentTime - at, "$what: it is lost at once")
        assertEquals<PeerConnectionFailureReason>(gone(end), lost.why, what)
    }

    private val aliceEnd = addressOf(ALICE, 4000)
    private val bobEnd = addressOf(BOB, 5000)

    @Test
    fun eitherSideSaysSoAtOnceAndARestartCarriesOn() {
        for (dead in listOf(aliceEnd, bobEnd)) {
            sessionTest {
                val p = TwoPeers(backgroundScope, testNet(latency = latency))
                val chat = p.connect()
                val id = chat.openId()
                assertEquals("before", TwoPeers.echo(chat, "before"))
                delay(20.seconds) // settled, with nothing on its way
                val hit = if (dead == aliceEnd) p.alice else p.bob
                val other = if (dead == aliceEnd) p.bob else p.alice
                val others = statesOf(other)
                mends(p, hit)
                val at = currentTime
                p.net.takeDown(dead)
                lost(hit, dead, "$dead")
                TwoPeers.connected(hit)
                assertEquals("after", TwoPeers.echo(chat, "after"))
                // The peer's data went to the dead socket until it had the offer: SCTP repeats it after a second.
                assertTrue(currentTime - at <= 1_500, "$dead: data after ${currentTime - at} ms")
                assertEquals(id, chat.openId())
                assertTrue(others.none { it is PeerConnectionState.Lost }, "$others")
            }
        }
    }

    @Test
    fun bothAtOnce() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet(latency = latency))
            val chat = p.connect()
            val id = chat.openId()
            delay(20.seconds)
            val at = currentTime
            p.net.takeDown(aliceEnd)
            p.net.takeDown(bobEnd)
            lost(p.alice, aliceEnd, "alice")
            lost(p.bob, bobEnd, "bob")
            p.alice.restartIce()
            p.negotiate()
            TwoPeers.connected(p.alice)
            assertEquals("after", TwoPeers.echo(chat, "after"))
            assertTrue(currentTime - at <= 1_000, "data after ${currentTime - at} ms")
            assertEquals(id, chat.openId())
        }

    /** Whatever flight of DTLS or SCTP is under way, it is repeated over the pair the restart finds. */
    @Test
    fun inTheHandshakeOfTheLayersAbove() {
        for (dead in listOf(aliceEnd, bobEnd)) {
            for (after in listOf(110, 130, 160, 190, 220, 250, 280, 310)) {
                sessionTest {
                    val what = "$dead after $after ms"
                    val p = TwoPeers(backgroundScope, testNet(latency = latency))
                    val chat = p.alice.createDataChannel(DataChannelConfig(label = "chat"))
                    p.negotiate()
                    delay(after.milliseconds)
                    val hit = if (dead == aliceEnd) p.alice else p.bob
                    p.net.takeDown(dead)
                    lost(hit, dead, what)
                    val at = currentTime
                    hit.restartIce()
                    p.negotiate(hit, if (dead == aliceEnd) p.bob else p.alice)
                    TwoPeers.connected(p.alice)
                    TwoPeers.connected(p.bob)
                    assertEquals("up", TwoPeers.echo(chat, "up"), what)
                    assertTrue(currentTime - at <= 4_000, "$what: data after ${currentTime - at} ms")
                }
            }
        }
    }

    /** The peer never answers the restart. The end is waited for no longer than for any other lost path, and it has the reason of the loss. */
    @Test
    fun whileARestartWaitsForItsAnswerThatNeverComes() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet(latency = latency))
            val chat = p.connect()
            val states = statesOf(p.alice)
            p.alice.restartIce()
            p.alice.setLocalDescription()
            delay(1.seconds)
            assertIs<PeerConnectionState.Restarting>(p.alice.connectionState.value)
            p.net.takeDown(aliceEnd)
            val at = currentTime
            val reading = async { chat.receiveEach { } }
            assertEquals<PeerConnectionFailureReason>(gone(aliceEnd), TwoPeers.failed(p.alice), "$states")
            assertEquals(120_000, currentTime - at)
            assertEquals<ChannelEnd>(ChannelEnd.Failed(gone(aliceEnd)), reading.await())
        }

    /** The restart is agreed on and looks for its pair: the data goes over to the first one that answers. */
    @Test
    fun whileARestartLooksForItsPair() {
        for (after in listOf(0, 10, 30, 60)) {
            sessionTest {
                val p = TwoPeers(backgroundScope, testNet(latency = latency))
                val chat = p.connect()
                delay(20.seconds)
                p.alice.restartIce()
                p.negotiate()
                delay(after.milliseconds)
                val at = currentTime
                p.net.takeDown(aliceEnd)
                assertEquals("after", TwoPeers.echo(chat, "after"), "after $after ms")
                assertTrue(currentTime - at <= 1_000, "after $after ms: data after ${currentTime - at} ms")
                TwoPeers.connected(p.alice)
            }
        }
    }

    /** With a policy the application is asked for the restart when the socket has gone, not when consent has expired. */
    @Test
    fun aPolicyAsksForTheRestartAtOnce() =
        sessionTest {
            val net = testNet(latency = latency)
            val config = PeerConnectionConfig.Default.withIceRestartPolicy(IceRestartPolicy.OnLostPath)
            val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000), config = config)
            val p = TwoPeers(backgroundScope, net, alice, session(backgroundScope, net, GenerationalGathering(BOB, 5000)))
            p.connect()
            delay(20.seconds)
            val at = currentTime
            net.takeDown(aliceEnd)
            alice.negotiationNeeded.first { it is NegotiationNeed.Needed }
            assertEquals(0, currentTime - at)
        }

    /** A session that closes its own sockets has lost nothing. */
    @Test
    fun aCloseIsNoLoss() =
        sessionTest {
            val p = TwoPeers(backgroundScope, testNet(latency = latency))
            val states = listOf(statesOf(p.alice), statesOf(p.bob))
            p.connect()
            delay(20.seconds)
            p.alice.close()
            p.bob.connectionState
                .takeWhile { it !is PeerConnectionState.Closed }
                .collect { }
            for (s in states) assertTrue(s.none { it is PeerConnectionState.Lost || it is PeerConnectionState.Failed }, "$s")
        }

    /** A socket that says nothing until something is sent, and then that its network is gone. */
    private class DiesOnSend(
        private val under: VirtualIceNetwork,
        private val which: TransportAddress,
    ) : IceNetwork by under {
        var dead = false

        override fun enter(): LoopNetwork =
            under.enter().wrapping { loop ->
                object : ParkedLoop by loop {
                    override fun open(
                        at: TransportAddress,
                        fragmentation: EndFragmentation,
                    ): EndOpened =
                        when (val opened = loop.open(at, fragmentation)) {
                            is EndOpened.Opened ->
                                if (at == which) EndOpened.Opened(opened.local, End(opened.link), opened.home) else opened
                            is EndOpened.None -> opened
                        }
                }
            }

        private inner class End(
            private val link: DatagramLink,
        ) : DatagramLink by link {
            override fun send(records: SendRecords): SendResult =
                if (dead) SendResult.Refused(DatagramRefusal.LinkRefusal.NetworkGone) else link.send(records)
        }
    }

    /** The host tells of it after the flush whose datagram was refused, when no other flush is due for a while. */
    @Test
    fun aSocketThatDiesOfASendIsNoticedInThatTurn() =
        sessionTest {
            val net = testNet(latency = latency)
            val dying = DiesOnSend(net, aliceEnd)
            val alice = session(backgroundScope, dying, GenerationalGathering(ALICE, 4000))
            val p = TwoPeers(backgroundScope, net, alice, session(backgroundScope, net, GenerationalGathering(BOB, 5000)))
            val chat = p.connect()
            delay(20.seconds)
            dying.dead = true
            chat.send("into nothing")
            lost(alice, aliceEnd, "sent")
        }
}

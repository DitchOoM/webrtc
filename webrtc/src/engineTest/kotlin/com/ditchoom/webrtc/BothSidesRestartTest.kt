package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Two phones that lose the path between them at the same moment, and both know another one: both ask for a restart, and one is enough. */
class BothSidesRestartTest {
    private sealed interface Signal {
        class Describe(
            val description: Description,
        ) : Signal

        class Trickle(
            val candidate: IceTrickle,
        ) : Signal
    }

    private class Phone(
        test: TestScope,
        net: VirtualIceNetwork,
        private val polite: Boolean,
        first: String,
        private val second: String,
        private var port: Int,
    ) {
        private val addresses = MutableStateFlow(listOf(first))
        private val monitor =
            object : NetworkMonitor {
                override fun interfaces() = addresses.value.map(::named)

                override val changes: Flow<List<LocalInterface>> get() = addresses.map { it.map(::named) }
            }

        private fun named(ip: String) = LocalInterface(NetworkId(ip), addressOf(ip, 0))

        val pc =
            session(
                test.backgroundScope,
                net,
                IceGatheringPolicy { GatherPlan(addresses.value.map { addressOf(it, port++) }) },
                config =
                    PeerConnectionConfig.Default
                        .withIceRestartPolicy(IceRestartPolicy.OnNetworkChange(monitor))
                        .withLostPathPatience(10.minutes),
            )

        fun getsAnother() {
            addresses.value += second
        }

        /** When it asked for a restart. */
        val asked = ArrayList<Long>()
        val inbox = Channel<Signal>(Channel.UNLIMITED)
        private var makingOffer = false
        private var ignoring = false

        /** The negotiation of the W3C's example, over a signalling that takes [delay]. */
        fun negotiate(
            test: TestScope,
            other: Phone,
            delay: Duration,
        ) {
            val scope = test.backgroundScope

            fun send(signal: Signal) {
                scope.launch {
                    delay(delay)
                    other.inbox.send(signal)
                }
            }
            scope.launch { for (c in pc.localIceCandidates) send(Signal.Trickle(c)) }
            scope.launch {
                pc.negotiationNeeded.collect {
                    if (it !is NegotiationNeed.Needed) return@collect
                    asked += test.currentTime
                    makingOffer = true
                    try {
                        pc.setLocalDescription().fold(
                            { description -> send(Signal.Describe(description)) },
                            { refused -> check(refused is WrongState) { "$refused" } },
                        )
                    } finally {
                        makingOffer = false
                    }
                }
            }
            scope.launch {
                for (signal in inbox) {
                    when (signal) {
                        is Signal.Trickle -> if (!ignoring) pc.addIceCandidate(signal.candidate).orFail()
                        is Signal.Describe -> {
                            val isOffer = signal.description is Description.Offer
                            val clash = isOffer && (makingOffer || pc.negotiation.value.state != SignalingState.Stable)
                            ignoring = !polite && clash
                            if (ignoring) continue
                            pc.setRemoteDescription(signal.description).orFail()
                            if (isOffer) send(Signal.Describe(pc.setLocalDescription().orFail()))
                        }
                    }
                }
            }
        }

        suspend fun connected() = pc.connectionState.first { it is PeerConnectionState.Connected }
    }

    @Test
    fun oneRestartIsMadeOfTwoAndThenThereIsNoOther() =
        sessionTest {
            for (signalling in listOf(1.milliseconds, 80.milliseconds, 700.milliseconds)) {
                val net = testNet()
                val alice = Phone(this, net, polite = true, ALICE, "10.0.0.9", 4000)
                val bob = Phone(this, net, polite = false, BOB, "10.0.0.8", 5000)
                alice.negotiate(this, bob, signalling)
                bob.negotiate(this, alice, signalling)
                val chat = alice.pc.createDataChannel(DataChannelConfig(label = "chat")).orFail()
                backgroundScope.launch {
                    bob.pc.incomingDataChannels.receiveAsFlow().collect { c ->
                        backgroundScope.launch { c.echoAll() }
                    }
                }
                for (phone in listOf(alice, bob)) phone.connected()
                assertEquals("before", TwoPeers.echo(chat, "before"))
                delay(20.seconds)
                for (phone in listOf(alice, bob)) phone.asked.clear()

                // The path between the first addresses is silent from now on.
                val first = listOf(ALICE, BOB).map { addressOf(it, 0).ip }
                net.net.dropRule =
                    VirtualDatagramNet.DropRule { from, to, _ ->
                        from.toTransportAddress().ip in first &&
                            to.toTransportAddress().ip in first
                    }
                for (phone in listOf(alice, bob)) phone.getsAnother()
                val began = currentTime
                assertEquals("after", TwoPeers.echo(chat, "after"), "with $signalling")
                assertTrue(currentTime - began < 12_000, "with $signalling it took ${currentTime - began} ms")
                delay(2.minutes)
                val asked = alice.asked.size + bob.asked.size
                assertTrue(asked in 1..3, "with $signalling: ${alice.asked} and ${bob.asked}")
                assertEquals("later", TwoPeers.echo(chat, "later"))
                for (phone in listOf(alice, bob)) assertTrue(phone.pc.connectionState.value is PeerConnectionState.Connected)
                for (phone in listOf(alice, bob)) phone.pc.close()
            }
        }

    /**
     * The second restart overtakes the end of the first one: a side that has nominated its pair already sends over it, while the other one, which has not
     * heard so yet, goes on to the next restart. It still hears what comes there.
     */
    @Test
    fun aRestartThatOvertakesAnotherOneLosesNothing() {
        for (phoneOffers in listOf(true, false)) {
            for (after in 65L..155L step 10) {
                sessionTest {
                    val world = RoamWorld(this, phoneOffers)
                    world.connected(quietly = true)
                    val at = currentTime
                    world.peer.pc.restartIce()
                    delay(after)
                    world.phone.pc.restartIce()
                    delay(5_000)
                    for (h in listOf(world.phone, world.peer)) {
                        assertTrue(h.longestSilence(at) <= 200, "after $after: silent for ${h.longestSilence(at)} ms")
                        assertEquals(1, h.ends.size)
                    }
                    world.nothingLostOrTwice()
                }
            }
        }
    }
}

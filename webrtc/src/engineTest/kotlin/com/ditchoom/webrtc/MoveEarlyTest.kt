@file:OptIn(InternalLinkLoopApi::class)

package com.ditchoom.webrtc

import com.ditchoom.datagramsim.wrapping
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.DefaultNetwork
import com.ditchoom.webrtc.ice.DefaultNetworks
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.ice.localSocket
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A phone goes from mobile back to its Wi-Fi, as measured on one: Wi-Fi becomes the default network while mobile still works, and two seconds later
 * mobile ends without a word. Both sides send ten numbered messages a second all the time, and the applications negotiate as the W3C's example does.
 */
class MoveEarlyTest {
    private sealed interface Signal {
        class Describe(
            val description: Description,
        ) : Signal

        class Trickle(
            val candidate: IceTrickle,
        ) : Signal
    }

    private class Host(
        private val world: World,
        private val polite: Boolean,
        first: String,
        private var port: Int,
        watches: Boolean,
    ) {
        private val test = world.test
        val addresses = MutableStateFlow(listOf(first))
        private val default = MutableStateFlow<DefaultNetwork>(DefaultNetwork.Is(NetworkId(first), setOf(addressOf(first, 0).ip)))

        private inner class Monitor :
            NetworkMonitor,
            DefaultNetworks {
            override fun interfaces() = addresses.value.map { LocalInterface(NetworkId(it), addressOf(it, 0)) }

            override val changes: Flow<List<LocalInterface>> get() = addresses.drop(1).map { interfaces() }

            override val defaultNetwork: Flow<DefaultNetwork> get() = default
        }

        val pc =
            NativePeerConnection(
                test.backgroundScope,
                world.tap,
                IceGatheringPolicy {
                    val found = addresses.value.map { addressOf(it, port++) }
                    delay(world.planTakes)
                    GatherPlan(found)
                },
                config =
                    PeerConnectionConfig.Default
                        .withIceRestartPolicy(if (watches) IceRestartPolicy.OnNetworkChange(Monitor()) else IceRestartPolicy.Manual)
                        .withLostPathPatience(10.minutes),
            )

        fun defaultIs(
            name: String,
            vararg ips: String,
        ) {
            default.value = DefaultNetwork.Is(NetworkId(name), ips.mapTo(LinkedHashSet()) { addressOf(it, 0).ip })
        }

        fun noDefault() {
            default.value = DefaultNetwork.None
        }

        /** When its application was asked for an offer. */
        val asked = ArrayList<Long>()

        /** When each number arrived. */
        val got = ArrayList<Pair<Int, Long>>()
        private val inbox = Channel<Signal>(Channel.UNLIMITED)
        private var makingOffer = false
        private var ignoring = false

        private fun send(
            to: Host,
            signal: Signal,
        ) {
            val takes = world.signalling
            if (takes == NEVER) return
            test.backgroundScope.launch {
                delay(takes)
                to.inbox.send(signal)
            }
        }

        fun negotiate(other: Host) {
            val scope = test.backgroundScope
            scope.launch { for (c in pc.localIceCandidates) send(other, Signal.Trickle(c)) }
            scope.launch {
                pc.negotiationNeeded.collect {
                    if (it !is NegotiationNeed.Needed) return@collect
                    asked += test.currentTime
                    makingOffer = true
                    try {
                        send(other, Signal.Describe(pc.setLocalDescription()))
                    } catch (e: WebRtcException) {
                        if (e.kind !is WebRtcErrorKind.UsedWrongly.WrongState) throw e
                    } finally {
                        makingOffer = false
                    }
                }
            }
            scope.launch {
                for (signal in inbox) {
                    when (signal) {
                        is Signal.Trickle -> if (!ignoring) pc.addIceCandidate(signal.candidate)
                        is Signal.Describe -> {
                            val isOffer = signal.description is Description.Offer
                            val clash = isOffer && (makingOffer || pc.negotiation.value.state != SignalingState.Stable)
                            ignoring = !polite && clash
                            if (ignoring) continue
                            pc.setRemoteDescription(signal.description)
                            if (isOffer) send(other, Signal.Describe(pc.setLocalDescription()))
                        }
                    }
                }
            }
        }

        fun talk(other: Host) {
            test.backgroundScope.launch {
                val channel = pc.createDataChannel(DataChannelConfig(label = "numbers"))
                channel.openId()
                var n = 0
                while (true) {
                    try {
                        channel.send("${n++}")
                    } catch (lost: WebRtcException) {
                        assertIs<WebRtcErrorKind.Network>(lost.kind)
                        n-- // what throws was not sent
                    }
                    delay(100)
                }
            }
            test.backgroundScope.launch {
                other.pc.incomingDataChannels
                    .receiveAsFlow()
                    .first { it.config.label == "numbers" }
                    .receiveEach { other.got += (it as ReceivedMessage.Text).text.toInt() to test.currentTime }
            }
        }

        fun longestSilence(since: Long): Long =
            (listOf(since) + got.map { it.second }.filter { it > since } + test.currentTime)
                .zipWithNext { a, b ->
                    b -
                        a
                }.max()

        fun local(): String {
            val path = (pc.connectionState.value as PeerConnectionState.Connected).path
            return (path as SelectedPath.Known)
                .pair.local.localSocket.ip
                .toString()
        }
    }

    private class World(
        val test: TestScope,
        phoneOffers: Boolean = true,
        peerWatches: Boolean = false,
        phoneWatches: Boolean = true,
    ) {
        /** From which address data left, and when, of both sides. */
        val rode = ArrayList<Pair<String, Long>>()
        val net = test.testNet().also { it.net.latencyNanos = LATENCY * 1_000_000 }
        var signalling = 40L

        /** The names of the STUN servers are looked up after the addresses were read. */
        var planTakes = 0L
        val tap = Tap(net) { ip, isData -> if (isData) rode += ip to test.currentTime }
        val phone = Host(this, polite = true, MOBILE, 4000, watches = phoneWatches)
        val peer = Host(this, polite = false, BOB, 5000, watches = peerWatches)
        private val dead = HashSet<String>()

        private val first = if (phoneOffers) phone else peer

        init {
            net.net.dropRule =
                VirtualDatagramNet.DropRule { from, to, _ ->
                    from.toTransportAddress().ip.toString() in dead || to.toTransportAddress().ip.toString() in dead
                }
        }

        fun dies(ip: String) {
            dead += ip
        }

        fun lives(ip: String) {
            dead -= ip
        }

        suspend fun connected() {
            phone.negotiate(peer)
            peer.negotiate(phone)
            phone.talk(peer)
            first.pc.createDataChannel(DataChannelConfig(label = "first"))
            phone.pc.connectionState.first { it is PeerConnectionState.Connected }
            peer.pc.connectionState.first { it is PeerConnectionState.Connected }
            peer.talk(phone)
            delay(8_000)
            assertEquals(MOBILE, phone.local())
            phone.asked.clear()
            peer.asked.clear()
        }

        /** Every number once, in order, and none missing before the last. */
        fun nothingLostOrTwice() {
            for (h in listOf(phone, peer)) assertEquals(h.got.indices.toList(), h.got.map { it.first })
        }

        /** The addresses the phone's data left from one after the other. */
        fun rodeSince(time: Long): List<String> {
            val on = ArrayList<String>()
            for ((ip, at) in rode) if (at >= time && ip.startsWith("10.0.1.") && on.lastOrNull() != ip) on += ip
            return on
        }
    }

    /** Says of each datagram from where it leaves and whether it is data: a DTLS record, whose first byte is from 20 to 63 (RFC 7983). */
    private class Tap(
        private val under: IceNetwork,
        private val left: (String, Boolean) -> Unit,
    ) : IceNetwork by under {
        override fun enter(): LoopNetwork =
            under.enter().wrapping { loop ->
                object : ParkedLoop by loop {
                    override fun open(
                        at: TransportAddress,
                        fragmentation: EndFragmentation,
                    ): EndOpened =
                        when (val opened = loop.open(at, fragmentation)) {
                            is EndOpened.Opened -> EndOpened.Opened(opened.local, End(opened.local.ip.toString(), opened.link))
                            is EndOpened.Refused -> opened
                        }
                }
            }

        private inner class End(
            private val ip: String,
            private val link: DatagramLink,
        ) : DatagramLink by link {
            override fun send(records: SendRecords): SendResult {
                val memory = records.memory
                val limit = memory.limit()
                memory.setLimit(memory.capacity)
                for (i in 0 until records.count) {
                    if (records.length(i) > 0) left(ip, memory.get(records.offset(i)).toInt() and 0xFF in 20..63)
                }
                memory.setLimit(limit)
                return link.send(records)
            }
        }
    }

    /** Wi-Fi comes, is the default network at once, and mobile ends without a word [MOBILE_STAYS] later. */
    private suspend fun World.returnsToWifi(): Long {
        val at = test.currentTime
        phone.addresses.value = listOf(MOBILE, WIFI)
        phone.defaultIs("wifi", WIFI)
        delay(MOBILE_STAYS)
        dies(MOBILE)
        return at
    }

    private fun aMove(
        phoneOffers: Boolean,
        peerWatches: Boolean = false,
    ) = runTest {
        val world = World(this, phoneOffers, peerWatches)
        world.connected()
        val at = world.returnsToWifi()
        delay(20_000)
        assertEquals(WIFI, world.phone.local())
        for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
        assertEquals(1, world.phone.asked.size, "${world.phone.asked}")
        assertEquals(listOf(MOBILE, WIFI), world.rodeSince(at), "never on both")
        world.nothingLostOrTwice()
    }

    @Test
    fun theDataIsOnWifiBeforeMobileEnds() = aMove(phoneOffers = true)

    /** Then the peer chooses the pair, as a browser may. */
    @Test
    fun alsoWhenThePeerChooses() = aMove(phoneOffers = false)

    @Test
    fun alsoWhenThePeerWatchesItsNetworkToo() = aMove(phoneOffers = true, peerWatches = true)

    @Test
    fun bothMoveAtOnce() =
        runTest {
            val world = World(this, peerWatches = true)
            world.connected()
            val at = currentTime
            world.peer.addresses.value = listOf(BOB, OTHER_BOB)
            world.peer.defaultIs("other", OTHER_BOB)
            world.returnsToWifi()
            world.dies(BOB)
            delay(20_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(OTHER_BOB, world.peer.local())
            for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
            assertTrue(world.phone.asked.size + world.peer.asked.size <= 2, "${world.phone.asked}, ${world.peer.asked}")
            world.nothingLostOrTwice()
        }

    @Test
    fun withoutThePolicyNothingIsAsked() =
        runTest {
            val world = World(this, phoneWatches = false)
            world.connected()
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(20_000)
            assertEquals(emptyList(), world.phone.asked)
            assertEquals(MOBILE, world.phone.local())
        }

    /** The network is there before it has an address, and nobody asks until it has one. */
    @Test
    fun theAddressComesLater() =
        runTest {
            val world = World(this)
            world.connected()
            val at = currentTime
            world.phone.defaultIs("wifi")
            delay(500)
            assertEquals(emptyList(), world.phone.asked)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(1)
            assertEquals(listOf(at + 500), world.phone.asked)
            delay(MOBILE_STAYS - 501)
            world.dies(MOBILE)
            delay(20_000)
            assertEquals(WIFI, world.phone.local())
            assertTrue(world.peer.longestSilence(at) <= 300)
            assertEquals(1, world.phone.asked.size)
        }

    /** The first address leads nowhere, the second one does, and the restart for the first has already ended on mobile. */
    @Test
    fun aSecondAddressIsTriedWhenTheFirstDidNotHelp() =
        runTest {
            val world = World(this)
            world.connected()
            val at = currentTime
            world.dies(WIFI)
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(500)
            world.phone.addresses.value = listOf(MOBILE, WIFI, WIFI_2)
            world.phone.defaultIs("wifi", WIFI, WIFI_2)
            delay(20_000)
            assertEquals(WIFI_2, world.phone.local())
            assertEquals(2, world.phone.asked.size, "${world.phone.asked.map { it - at }}")
            assertTrue(world.peer.longestSilence(at) <= 300)
            world.nothingLostOrTwice()
        }

    /** The second address comes while the descriptions for the first are on their way, and the first one works. */
    @Test
    fun aSecondAddressIsNotTriedWhenTheFirstHelps() =
        runTest {
            val world = World(this)
            world.connected()
            val at = currentTime
            world.signalling = 700
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(500)
            world.phone.addresses.value = listOf(MOBILE, WIFI, WIFI_2)
            world.phone.defaultIs("wifi", WIFI, WIFI_2)
            delay(20_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(listOf(0L), world.phone.asked.map { it - at })
            world.nothingLostOrTwice()
        }

    /** Wi-Fi is the default network and leads nowhere: the call stays where it was, and it is tried once. */
    @Test
    fun aWifiThatLeadsNowhereChangesNothing() =
        runTest {
            for (phoneOffers in listOf(true, false)) {
                val world = World(this, phoneOffers)
                world.connected()
                val at = currentTime
                world.dies(WIFI)
                world.phone.addresses.value = listOf(MOBILE, WIFI)
                world.phone.defaultIs("wifi", WIFI)
                delay(60_000)
                assertEquals(MOBILE, world.phone.local())
                for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
                assertEquals(1, world.phone.asked.size)
                world.nothingLostOrTwice()
            }
        }

    /** Nobody carries the restart out: the data goes on over mobile as long as that works. */
    @Test
    fun withoutSignallingTheOldPathServesOn() =
        runTest {
            val world = World(this)
            world.connected()
            world.signalling = NEVER
            val at = currentTime
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(120_000)
            for (h in listOf(world.phone, world.peer)) {
                assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
            }
            assertEquals(1, world.phone.asked.size)
            assertIs<PeerConnectionState.Restarting>(world.phone.pc.connectionState.value)
            world.nothingLostOrTwice()
        }

    /** The descriptions take longer than mobile stays: silent from its end until the answer is here, and not longer. */
    @Test
    fun slowSignallingCostsWhatItIsLate() =
        runTest {
            val world = World(this)
            world.connected()
            world.signalling = 2_000
            val at = world.returnsToWifi()
            delay(30_000)
            val late = 2 * world.signalling - MOBILE_STAYS
            assertTrue(world.phone.longestSilence(at) <= late + 1_000, "silent for ${world.phone.longestSilence(at)} ms")
            assertEquals(WIFI, world.phone.local())
            world.nothingLostOrTwice()
        }

    /** Back and forth a second each: the pauses grow, and once it is quiet the data is where the system sends. */
    @Test
    fun aFlappingNetworkIsNotFollowedEachTime() =
        runTest {
            val world = World(this)
            world.connected()
            val at = currentTime
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            repeat(30) {
                world.phone.defaultIs("wifi", WIFI)
                delay(500)
                world.phone.defaultIs("mobile", MOBILE)
                delay(500)
            }
            world.phone.defaultIs("wifi", WIFI)
            delay(60_000)
            assertEquals(WIFI, world.phone.local())
            assertEquals(FLAPPING, world.phone.asked.map { it - at })
            for (h in listOf(world.phone, world.peer)) assertTrue(h.longestSilence(at) <= 300, "silent for ${h.longestSilence(at)} ms")
            world.nothingLostOrTwice()
        }

    /** A cable beside the default network, or a tunnel: a pair that never stood on the default network is not moved. */
    @Test
    fun aPairOnAnotherNetworkStays() =
        runTest {
            val world = World(this)
            world.phone.defaultIs("office", "10.0.1.20")
            world.connected()
            world.phone.addresses.value = listOf(MOBILE, WIFI)
            world.phone.defaultIs("wifi", WIFI)
            delay(20_000)
            assertEquals(emptyList(), world.phone.asked)
        }

    /**
     * On the phone, leaving Wi-Fi: the first restart finds only an interface it may not use, after the peer has answered it already, and mobile comes 0.4
     * seconds later.
     */
    @Test
    fun aRestartThatFoundNoEndIsAskedForAgain() =
        runTest {
            // The last one: mobile comes after the addresses were read, and before what they lead to is known.
            for ((signalling, planTakes, comes) in listOf(
                Triple(1L, 0L, 400L),
                Triple(1L, 10L, 400L),
                Triple(40L, 100L, 400L),
                Triple(1L, 100L, 50L),
            )) {
                val world = World(this)
                world.net.refuses = { it.ip == addressOf(REFUSED, 0).ip }
                world.connected()
                world.signalling = signalling
                world.planTakes = planTakes
                val at = currentTime
                world.dies(MOBILE)
                world.phone.noDefault()
                world.phone.addresses.value = listOf(REFUSED)
                delay(comes)
                world.phone.addresses.value = listOf(REFUSED, WIFI)
                delay(20_000)
                assertEquals(WIFI, world.phone.local())
                assertTrue(
                    world.phone.longestSilence(at) <= 2_000,
                    "with $signalling, $planTakes, $comes: silent for ${world.phone.longestSilence(at)} ms",
                )
                assertEquals(2, world.phone.asked.size, "with $signalling, $planTakes, $comes: ${world.phone.asked.map { it - at }}")
                world.nothingLostOrTwice()
            }
        }

    private companion object {
        const val LATENCY = 25L
        const val MOBILE_STAYS = 2_000L
        const val NEVER = Long.MAX_VALUE
        const val MOBILE = "10.0.1.1"
        const val WIFI = "10.0.1.9"
        const val WIFI_2 = "10.0.1.10"
        const val REFUSED = "10.0.1.7"
        const val OTHER_BOB = "10.0.0.8"
        val FLAPPING = listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L)
    }
}

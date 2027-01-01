package com.ditchoom.webrtc

import com.ditchoom.datagramsim.wrapping
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.network.NetworkKind
import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.DefaultNetwork
import com.ditchoom.webrtc.ice.DefaultNetworks
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.Jitter
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkImprovements
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.NewAddresses
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.ice.SecondRoute
import com.ditchoom.webrtc.ice.localSocket
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sdp.SignalingState
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private sealed interface RoamSignal {
    class Describe(
        val description: Description,
    ) : RoamSignal

    class Trickle(
        val candidate: IceTrickle,
    ) : RoamSignal
}

/** One side: its addresses, what its system says of them, its application and its messages. */
internal class RoamHost(
    private val world: RoamWorld,
    private val polite: Boolean,
    first: String,
    private var port: Int,
    watches: Boolean,
) {
    private val test = world.test
    val addresses = MutableStateFlow(listOf(first))
    private val default =
        MutableStateFlow<DefaultNetwork>(
            DefaultNetwork.Is(NetworkId(first), setOf(addressOf(first, 0).ip), NetworkKind.Wifi),
        )

    private inner class Monitor :
        NetworkMonitor,
        DefaultNetworks,
        NetworkImprovements {
        override fun interfaces() = addresses.value.map { LocalInterface(world.networkOf(it), addressOf(it, 0)) }

        override val changes: Flow<List<LocalInterface>> get() =
            if (world.hearing ==
                Hearing.Nothing
            ) {
                emptyFlow()
            } else {
                addresses.drop(1).map { interfaces() }
            }

        override val defaultNetwork: Flow<DefaultNetwork>
            get() = if (world.hearing == Hearing.All) default else flowOf(DefaultNetwork.Untold)

        override val improvements: Flow<Unit>
            get() =
                if (world.hearing == Hearing.All) {
                    default
                        .distinctUntilChanged {
                            a,
                            b,
                            ->
                            a is DefaultNetwork.Is && b is DefaultNetwork.Is && a.id == b.id
                        }.drop(1)
                        .filter { it is DefaultNetwork.Is }
                        .map { }
                } else {
                    emptyFlow()
                }
    }

    val pc =
        session(
            test.backgroundScope,
            world.tap,
            IceGatheringPolicy {
                val found = addresses.value.map { addressOf(it, port++) }
                delay(world.planTakes)
                GatherPlan(found, stunServers = world.stun, newAddresses = NewAddresses.GetAnEnd())
            },
            config =
                PeerConnectionConfig.Default
                    .withIceRestartPolicy(if (watches) IceRestartPolicy.OnNetworkChange(Monitor()) else IceRestartPolicy.Manual)
                    .withLostPathPatience(world.patience)
                    .withSecondRoute(world.second),
            jitter = Jitter(Random(port)::nextDouble),
        )

    /** What it told the peer to trickle, and when. */
    val told = ArrayList<Pair<IceTrickle, Long>>()

    /** The addresses it told candidates of since [time]. */
    fun toldOf(time: Long = 0): List<String> =
        told.filter { it.second >= time }.mapNotNull { (it.first as? IceTrickle.Candidate)?.line?.split(' ')?.get(4) }

    /** Nothing of a generation is told after its end of candidates (RFC 8838 section 13). */
    fun nothingAfterTheEnd() {
        val ended = HashSet<CandidateGeneration>()
        for ((trickle, at) in told) {
            when (trickle) {
                is IceTrickle.Candidate -> assertFalse(trickle.generation in ended, "$trickle at $at")
                is IceTrickle.EndOfCandidates -> assertTrue(ended.add(trickle.generation), "told twice")
            }
        }
    }

    val ends: List<TransportAddress> get() = world.net.openEnds.filter { it.ip.toString().startsWith(network) }
    private val network = first.substringBeforeLast('.') + "."

    fun defaultIs(
        name: String,
        vararg ips: String,
        kind: NetworkKind = NetworkKind.Wifi,
    ) {
        default.value = DefaultNetwork.Is(NetworkId(name), ips.mapTo(LinkedHashSet()) { addressOf(it, 0).ip }, kind)
    }

    fun noDefault() {
        default.value = DefaultNetwork.None
    }

    /** When its application was asked for an offer. */
    val asked = ArrayList<Long>()

    /** How many answers came for an offer that is no more. */
    var refused = 0

    /** When the connection took a number from it for the last time. */
    var lastSaid = 0L
        private set

    /** When each number arrived. */
    val got = ArrayList<Pair<Int, Long>>()
    private val inbox = Channel<RoamSignal>(Channel.UNLIMITED)
    private var makingOffer = false
    private var ignoring = false

    private fun send(
        to: RoamHost,
        signal: RoamSignal,
    ) {
        val takes = world.signalling
        val later = if (signal is RoamSignal.Trickle) world.tricklesLater() else 0
        if (takes == NEVER) return
        test.backgroundScope.launch {
            delay(takes + later)
            world.signalsPass.first { it }
            to.inbox.send(signal)
        }
    }

    fun negotiate(other: RoamHost) {
        val scope = test.backgroundScope
        scope.launch {
            for (c in pc.localIceCandidates) {
                told += c to test.currentTime
                send(other, RoamSignal.Trickle(c))
            }
        }
        scope.launch {
            pc.negotiationNeeded.collect {
                if (it !is NegotiationNeed.Needed) return@collect
                asked += test.currentTime
                delay(world.offerTakes)
                makingOffer = true
                try {
                    pc.setLocalDescription().fold(
                        { description -> send(other, RoamSignal.Describe(description)) },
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
                    is RoamSignal.Trickle -> if (!ignoring) pc.addIceCandidate(signal.candidate).orFail()
                    is RoamSignal.Describe -> {
                        val isOffer = signal.description is Description.Offer
                        val clash = isOffer && (makingOffer || pc.negotiation.value.state != SignalingState.Stable)
                        ignoring = !polite && clash
                        if (ignoring) continue
                        val notTaken = pc.setRemoteDescription(signal.description).failureOrNull()
                        if (notTaken != null) {
                            check(world.answersMayComeLate && !isOffer) { "$notTaken" }
                            refused++
                            continue
                        }
                        if (isOffer) send(other, RoamSignal.Describe(pc.setLocalDescription().orFail()))
                    }
                }
            }
        }
    }

    fun talk(other: RoamHost) {
        test.backgroundScope.launch {
            val channel = pc.createDataChannel(DataChannelConfig(label = "numbers")).orFail()
            channel.openId()
            var n = 0
            val began = test.currentTime
            while (true) {
                val lost = channel.send("${n++}").failureOrNull()
                if (lost == null) {
                    lastSaid = test.currentTime
                } else {
                    if (lost.isClosing()) return@launch // the test is over
                    assertTrue(lost.isLostPath(), "$lost")
                    n-- // what is not sent is not said
                }
                // A wait of its own kind, so that the tests that never are quiet keep the order of their timers to the millisecond.
                if (world.pace.value == STOPPED) return@launch
                if (world.pace.value == TALKING) {
                    delay(TALKING)
                } else {
                    withTimeoutOrNull(QUIET) { world.pace.first { it == TALKING } }
                    // Back where its 100 ms were: a number in flight when a network dies waits for its retransmission for a second, so where in the
                    // 100 ms the death falls is a part of what a test sees, and it must not depend on how long the quiet was.
                    delay(((began - test.currentTime) % TALKING + TALKING) % TALKING)
                }
            }
        }
        test.backgroundScope.launch {
            other.pc.incomingDataChannels
                .receiveAsFlow()
                .firstOrNull { it.config.label == "numbers" }
                ?.receiveEach { other.got += (it as ReceivedMessage.Text).text.toInt() to test.currentTime }
        }
    }

    fun longestSilence(
        since: Long,
        until: Long = test.currentTime,
    ): Long =
        (listOf(since) + got.map { it.second }.filter { it in (since + 1)..until } + until)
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

/** What a phone's system tells of its networks. */
internal enum class Hearing {
    /** Its addresses and its default network. */
    All,

    /** Its addresses, as on Linux and Windows. */
    Addresses,

    /** Nothing, although it goes over to another network: Android called a dead Wi-Fi validated for 11.5 seconds. */
    Nothing,
}

/** A phone and its peer on the virtual network. */
internal class RoamWorld(
    val test: TestScope,
    phoneOffers: Boolean = true,
    peerWatches: Boolean = false,
    phoneWatches: Boolean = true,
    val hearing: Hearing = Hearing.All,
    /** They never answer, and each end waits for them: that long a generation may still tell candidates. */
    val stun: List<TransportAddress> = emptyList(),
    val second: SecondRoute = SecondRoute.Ready,
    val patience: Duration = 10.minutes,
) {
    /** While it is false what the two sides signal waits. */
    val signalsPass = MutableStateFlow(true)

    /** While it is true nothing reaches anybody. */
    var isDark = false

    /** From which address data left, and when, of both sides. */
    val rode = ArrayList<Pair<String, Long>>()
    val net = test.testNet().also { it.net.latencyNanos = LATENCY * 1_000_000 }
    var signalling = 40L

    /** How often each side says a number: [TALKING], or [QUIET] while a test only waits. */
    val pace = MutableStateFlow(TALKING)

    /**
     * Waits [ms] while the two sides say a number only now and then. Every number is a datagram each way, sealed and opened and acknowledged: an hour of a
     * number each 100 ms is 72 000 of them and 440 000 turns of the loops, against 16 000 for an hour in which nothing is said. Where a test looks at the data
     * in a stretch (a silence, a lost number, the address it rode from) it says so by not using this there. The last [lead] ms of it are as before, with a
     * number each 100 ms: what comes after is not met by connections that have been still for a long time (their first retransmission waits a whole second).
     */
    suspend fun quiet(
        ms: Long,
        lead: Long = LEAD,
    ) {
        pace.value = QUIET
        try {
            delay(ms - lead)
        } finally {
            pace.value = TALKING
        }
        delay(lead)
    }

    /** An application here takes offers back, and goes on when an answer to one of them comes after that. */
    var answersMayComeLate = false

    /** The network that has an address: each its own one, unless a test says otherwise. */
    var networkOf: (String) -> NetworkId = ::NetworkId

    /** How much longer than a description each candidate takes. */
    var tricklesLater: () -> Long = { 0 }

    /** How long an application takes to make an offer when it is asked for one. */
    var offerTakes = 0L

    /** The names of the STUN servers are looked up after the addresses were read. */
    var planTakes = 0L

    /** How many checks each address has sent, whatever for. */
    val checks = HashMap<String, Int>()
    val tap: IceNetwork =
        Tap(net) { ip, what ->
            when (what) {
                Sent.Data -> rode += ip to test.currentTime
                Sent.Check -> checks[ip] = (checks[ip] ?: 0) + 1
                Sent.Other -> Unit
            }
        }
    val phone = RoamHost(this, polite = true, MOBILE, 4000, watches = phoneWatches)
    val peer = RoamHost(this, polite = false, BOB, 5000, watches = peerWatches)
    private val dead = HashSet<String>()

    private val first = if (phoneOffers) phone else peer

    init {
        // A test that makes a world for each of its cases leaves the ones before it behind, and they would say a number each 100 ms for as long as it runs: the
        // fourth world would pay for the three before it.
        val held = test.coroutineContext.held
        held.worldsTalk?.value = STOPPED
        held.worldsTalk = pace
        net.net.dropRule =
            VirtualDatagramNet.DropRule { from, to, _ ->
                isDark || from.toTransportAddress().ip.toString() in dead || to.toTransportAddress().ip.toString() in dead
            }
    }

    fun dies(ip: String) {
        dead += ip
    }

    fun lives(ip: String) {
        dead -= ip
    }

    suspend fun begins(): DataChannel {
        phone.negotiate(peer)
        peer.negotiate(phone)
        phone.talk(peer)
        return first.pc.createDataChannel(DataChannelConfig(label = "first")).orFail()
    }

    /** [quietly]: the eight seconds after the first two are quiet, as in most tests. A test whose figures are exact, down to the millisecond, leaves them as they were. */
    suspend fun connected(quietly: Boolean = false) {
        val begins = test.currentTime
        val channel = begins()
        phone.pc.connectionState.first { it is PeerConnectionState.Connected }
        peer.pc.connectionState.first { it is PeerConnectionState.Connected }
        channel.state.first { it is DataChannelState.Open }
        // At fixed times, so that how fast it connects is not in the figures of what comes after.
        delay(begins + 2_000 - test.currentTime)
        peer.talk(phone)
        if (quietly) quiet(8_000) else delay(8_000)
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

internal enum class Sent {
    /** A DTLS record, whose first byte is from 20 to 63 (RFC 7983). */
    Data,

    /** A STUN request (RFC 8489 section 5). */
    Check,

    Other,
}

/** Says of each datagram from where it leaves and what it is. */
private class Tap(
    private val under: IceNetwork,
    private val left: (String, Sent) -> Unit,
) : IceNetwork by under {
    override fun enter(): LoopNetwork =
        under.enter().wrapping { loop ->
            object : ParkedLoop by loop {
                override fun open(
                    at: TransportAddress,
                    fragmentation: EndFragmentation,
                ): EndOpened =
                    when (val opened = loop.open(at, fragmentation)) {
                        is EndOpened.Opened -> EndOpened.Opened(opened.local, End(opened.local.ip.toString(), opened.link), opened.home)
                        is EndOpened.None -> opened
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
                if (records.length(i) < 2) continue
                val first = memory.get(records.offset(i)).toInt() and 0xFF
                val second = memory.get(records.offset(i) + 1).toInt() and 0xFF
                left(
                    ip,
                    when {
                        first in 20..63 -> Sent.Data
                        first == 0 && second == 1 -> Sent.Check
                        else -> Sent.Other
                    },
                )
            }
            memory.setLimit(limit)
            return link.send(records)
        }
    }
}

internal const val TALKING = 100L

/** The world is not the newest of its test any more: nothing more is said in it. */
internal const val STOPPED = -1L
internal const val QUIET = 10_000L
internal const val LEAD = 3_000L
internal const val LATENCY = 25L
internal const val NEVER = Long.MAX_VALUE
internal const val MOBILE = "10.0.1.1"
internal const val WIFI = "10.0.1.9"

@file:OptIn(InternalLinkLoopApi::class)

package com.ditchoom.webrtc

import com.ditchoom.datagramsim.wrapping
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkImprovements
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A lift: every path is silent for a while, and then one is back. Both sides send ten messages a second all the time. Measured is how long after the doors
 * open the first message arrives on each side.
 */
class ElevatorTest {
    private enum class Doors {
        /** The network is back and nobody says so. */
        Silent,

        /** The system says that the network is better, and the address is the one it was. */
        BetterNetwork,

        /** The phone has another address. */
        OtherAddress,
    }

    private enum class Peer {
        Ours,

        /** It asks for nothing but consent, by its own clock. */
        OnItsOwnClock,
    }

    private class Back(
        val toPhone: Long,
        val toPeer: Long,
    ) {
        val last get() = maxOf(toPhone, toPeer)

        override fun toString() = "to the phone after $toPhone ms, to the peer after $toPeer ms"
    }

    private class Lift(
        private val test: TestScope,
        private val peerIs: Peer,
    ) {
        private val net = test.testNet().also { it.net.latencyNanos = LATENCY * 1_000_000 }
        private val addresses = MutableStateFlow(listOf(ALICE))
        private val better = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        private var port = 4000
        private val monitor =
            object : NetworkMonitor, NetworkImprovements {
                override fun interfaces() = addresses.value.map { LocalInterface(NetworkId(it), addressOf(it, 0)) }

                override val changes: Flow<List<LocalInterface>> get() = addresses.drop(1).map { interfaces() }

                override val improvements: Flow<Unit> get() = better
            }
        private val phonesWire = Tap(net) { test.currentTime }
        private val peersWire = Tap(net) { test.currentTime }
        private val phone =
            session(
                test.backgroundScope,
                phonesWire,
                IceGatheringPolicy { GatherPlan(addresses.value.map { addressOf(it, port++) }) },
                config =
                    PeerConnectionConfig.Default
                        .withIceRestartPolicy(IceRestartPolicy.OnNetworkChange(monitor))
                        .withLostPathPatience(5.minutes),
            )
        private val peer =
            session(
                test.backgroundScope,
                peersWire,
                GenerationalGathering(BOB, 5000),
                config = PeerConnectionConfig.Default.withLostPathPatience(5.minutes),
            )
        private var dark = false

        init {
            net.net.dropRule =
                VirtualDatagramNet.DropRule { from, _, _ ->
                    val isPeers = from.toTransportAddress().ip == addressOf(BOB, 0).ip
                    val isExtra = (if (isPeers) peersWire else phonesWire).nextIsExtra()
                    dark || (isPeers && isExtra && peerIs == Peer.OnItsOwnClock)
                }
            test.backgroundScope.launch { phone.hearAll(peer.localIceCandidates) }
            test.backgroundScope.launch { peer.hearAll(phone.localIceCandidates) }
        }

        private suspend fun negotiate() {
            phone.offerTo(peer)
            peer.answerTo(phone)
        }

        private fun hear(
            at: NativePeerConnection,
            times: MutableList<Long>,
        ) = test.backgroundScope.launch {
            at.incomingDataChannels
                .receiveAsFlow()
                .first()
                .receiveEach { times += test.currentTime }
        }

        private fun talk(channel: DataChannel) =
            test.backgroundScope.launch {
                while (true) {
                    try {
                        channel.send("x".padEnd(100))
                    } catch (lost: WebRtcException) {
                        if (lost.kind is WebRtcErrorKind.Closed) return@launch // the test is over
                        assertIs<WebRtcErrorKind.Network>(lost.kind)
                    }
                    delay(100)
                }
            }

        /**
         * Consent lasts 30 seconds from the last answer, which each side has got at most [FRESH] before the doors close: with that, 25 seconds are always
         * survived, and not by luck.
         */
        suspend fun ride(
            away: Long,
            doors: Doors,
        ): Back {
            val atPhone = ArrayList<Long>()
            val atPeer = ArrayList<Long>()
            hear(phone, atPhone)
            hear(peer, atPeer)
            val up = phone.createDataChannel("up")
            val down = peer.createDataChannel("down")
            negotiate()
            up.openId()
            down.openId()
            test.backgroundScope.launch { phone.negotiationNeeded.collect { if (it is NegotiationNeed.Needed) negotiate() } }
            delay(5_000)
            while (test.currentTime - minOf(phonesWire.answersSentAt, peersWire.answersSentAt) > FRESH) delay(10)
            dark = true
            talk(up)
            talk(down)
            delay(away)
            assertTrue(atPhone.isEmpty() && atPeer.isEmpty())
            dark = false
            val opened = test.currentTime
            when (doors) {
                Doors.Silent -> Unit
                Doors.BetterNetwork -> better.tryEmit(Unit)
                Doors.OtherAddress -> addresses.value = listOf(OTHER)
            }
            while (atPhone.isEmpty() || atPeer.isEmpty()) {
                delay(1)
                check(test.currentTime - opened < 60_000) { "$away, $doors: nothing comes" }
            }
            return Back(atPhone.first() - opened, atPeer.first() - opened)
        }
    }

    /** Sees what one side sends: which of its checks are more than consent asks for, and when it answered the other side's last. */
    private class Tap(
        private val under: IceNetwork,
        private val now: () -> Long,
    ) : IceNetwork by under {
        var answersSentAt = 0L
            private set
        private val extra = ArrayDeque<Boolean>()

        /** Asked by the network for each datagram, in the order they are sent. */
        fun nextIsExtra(): Boolean = extra.removeFirstOrNull() == true

        override fun enter(): LoopNetwork =
            under.enter().wrapping { loop ->
                object : ParkedLoop by loop {
                    override fun open(
                        at: TransportAddress,
                        fragmentation: EndFragmentation,
                    ): EndOpened =
                        when (val opened = loop.open(at, fragmentation)) {
                            is EndOpened.Opened -> EndOpened.Opened(opened.local, End(opened.link))
                            is EndOpened.Refused -> opened
                        }
                }
            }

        private inner class End(
            private val link: DatagramLink,
        ) : DatagramLink by link {
            private val openedAt = now()
            private var lastCheckAt = openedAt

            /** [first] are the first two bytes, which say of a STUN message that it is a request, or an answer that says yes (RFC 8489 section 5). */
            private fun see(first: Int) {
                val isRequest = first == 0x0001
                if (first == 0x0101) answersSentAt = now()
                val isExtra = isRequest && now() - openedAt > ESTABLISHED && now() - lastCheckAt < 3_900
                if (isRequest && !isExtra) lastCheckAt = now()
                extra += isExtra
            }

            override fun send(records: SendRecords): SendResult {
                val memory = records.memory
                val limit = memory.limit()
                memory.setLimit(memory.capacity)
                extra.clear()
                for (i in 0 until records.count) {
                    val at = records.offset(i)
                    see(if (records.length(i) < 2) -1 else (memory.get(at).toInt() and 0xFF shl 8) or (memory.get(at + 1).toInt() and 0xFF))
                }
                memory.setLimit(limit)
                return link.send(records)
            }
        }
    }

    private fun ride(
        away: Long,
        doors: Doors,
        peer: Peer,
    ): Back {
        lateinit var back: Back
        sessionTest { back = Lift(this, peer).ride(away, doors) }
        return back
    }

    /** A check goes out at once, or half a second after the last one, and then the oldest message goes with its answer. */
    @Test
    fun withASignOfTheNetworkItIsBackAtOnce() {
        for (peer in Peer.entries) {
            for (away in listOf(10_000L, 25_000L)) {
                val back = ride(away, Doors.BetterNetwork, peer)
                assertTrue(back.toPeer <= HALF_A_SECOND + 4 * LATENCY, "$away, $peer: $back")
            }
        }
    }

    /** The longest pause is 2.4 seconds. Both sides ask, and the check of the one is a sign for the other. */
    @Test
    fun withoutASignItIsBackAfterAPause() {
        for (away in listOf(10_000L, 25_000L)) {
            val back = ride(away, Doors.Silent, Peer.Ours)
            assertTrue(back.last <= LONGEST_PAUSE + HALF_A_SECOND + 6 * LATENCY, "$away: $back")
            val alone = ride(away, Doors.Silent, Peer.OnItsOwnClock)
            assertTrue(alone.toPeer <= LONGEST_PAUSE + 4 * LATENCY, "$away: $alone")
            // What this peer sends waits for its own check, which is at most six seconds away. After 25 seconds that may be too late for its consent, and
            // then the phone's restart brings it back.
            if (away == 10_000L) assertTrue(alone.toPhone <= 6_000 + 4 * LATENCY, "$away: $alone")
        }
    }

    /** Consent is over, and one restart has found nothing already. The sign asks for another one at once, instead of after its pause. */
    @Test
    fun afterAMinuteASignAsksForTheRestart() {
        for (peer in Peer.entries) {
            val back = ride(60_000, Doors.BetterNetwork, peer)
            assertTrue(back.last <= 1_500, "$peer: $back")
        }
    }

    /** The old address is dead, so only a restart helps, and the new one asks for it. */
    @Test
    fun withAnotherAddressARestartFollowsAtOnce() {
        for (away in listOf(10_000L, 25_000L, 60_000L)) {
            val back = ride(away, Doors.OtherAddress, Peer.Ours)
            assertTrue(back.last <= 1_500, "$away: $back")
        }
    }

    private companion object {
        const val LATENCY = 25L
        const val FRESH = 2_000L

        /** A new end finds its pair in this time, and every peer checks as often as it likes for that. */
        const val ESTABLISHED = 1_000L
        const val HALF_A_SECOND = 500L
        const val LONGEST_PAUSE = 2_400L
        const val OTHER = "10.0.0.9"
    }
}

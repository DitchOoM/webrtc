package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NetworkMonitor
import com.ditchoom.webrtc.ice.NewAddresses
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** [IceRestartPolicy.Automatic], which is what an application gets that sets nothing. */
class AutomaticRestartTest {
    private class Monitor : NetworkMonitor {
        val has = MutableStateFlow(listOf(on(ALICE)))
        var listeners = 0
        var registered = 0

        override fun interfaces() = has.value

        override val changes: Flow<List<LocalInterface>> =
            has
                .drop(1)
                .onStart {
                    listeners++
                    registered++
                }.onCompletion { listeners-- }
    }

    private suspend fun TestScope.connected(watched: () -> WatchedNetwork): TwoPeers {
        val net = testNet()
        val policy = PeerConnectionConfig.Default.withIceRestartPolicy(IceRestartPolicy.Automatic)
        val p =
            TwoPeers(
                backgroundScope,
                net,
                session(backgroundScope, net, GenerationalGathering(ALICE, 4000), config = policy, watched = watched),
                session(backgroundScope, net, GenerationalGathering(BOB, 5000)),
            )
        p.connect()
        return p
    }

    @Test
    fun itIsTheDefaultOfAnApplication() {
        assertEquals<IceRestartPolicy>(IceRestartPolicy.Automatic, OwnStackConfig.Builder().build().iceRestart)
        assertEquals<IceRestartPolicy>(IceRestartPolicy.Manual, PeerConnectionConfig.Default.iceRestartPolicy)
    }

    /** Nobody looks at `negotiationNeeded`, or the way to the peer is gone: the connection stays what it is. */
    @Test
    fun anApplicationWithoutSignallingSeesTheNeedAndNothingElse() =
        sessionTest {
            val monitor = Monitor()
            val p = connected { WatchedNetwork.By(monitor) }
            val before = p.alice.connectionState.value
            monitor.has.value = listOf(on(ALICE), on("10.0.0.77"))
            delay(1.seconds)
            assertIs<NegotiationNeed.Needed>(p.alice.negotiationNeeded.value)
            delay(5.minutes)
            assertEquals(before, p.alice.connectionState.value)
            assertEquals(before, assertIs<PeerConnectionState.Connected>(before))
        }

    @Test
    fun withoutAMonitorItIsManual() =
        sessionTest {
            for (nothing in listOf({ WatchedNetwork.None }, { error("the interfaces cannot be read") })) {
                val p = connected(nothing)
                p.net.net.dropRule =
                    com.ditchoom.io.testkit.datagram.VirtualDatagramNet
                        .DropRule { _, _, _ -> true }
                p.alice.connectionState.first { it is PeerConnectionState.Lost }
                delay(1.seconds)
                assertEquals<NegotiationNeed>(NegotiationNeed.NotNeeded, p.alice.negotiationNeeded.value)
            }
        }

    /**
     * A restart on no network does not say that it has no more candidates, because it waits for the first network that comes. When the monitor stops, nobody
     * would tell of that one, and the peer hears the end.
     */
    @Test
    fun whenTheMonitorStopsNobodyWaitsForANetwork() =
        sessionTest {
            val stops = CompletableDeferred<Unit>()
            val monitor =
                object : NetworkMonitor {
                    val has = MutableStateFlow(listOf(on(ALICE)))

                    override fun interfaces() = has.value

                    override val changes: Flow<List<LocalInterface>> =
                        merge(
                            has.drop(1),
                            flow {
                                stops.await()
                                error("it stops")
                            },
                        )
                }
            val gathering =
                IceGatheringPolicy {
                    GatherPlan(monitor.has.value.map { TransportAddress(it.address.ip, 0u) }, newAddresses = NewAddresses.GetAnEnd())
                }
            val net = testNet()
            val policy = PeerConnectionConfig.Default.withIceRestartPolicy(IceRestartPolicy.OnNetworkChange(monitor))
            val p =
                TwoPeers(
                    backgroundScope,
                    net,
                    session(backgroundScope, net, gathering, config = policy),
                    session(backgroundScope, net, GenerationalGathering(BOB, 5000)),
                )
            p.connect()
            monitor.has.value = emptyList()
            delay(1.seconds)
            val before = p.endsToldByAlice
            p.alice.restartIce()
            p.alice.setLocalDescription().orFail()
            delay(5.seconds)
            assertEquals(before, p.endsToldByAlice)
            stops.complete(Unit)
            delay(1.seconds)
            assertEquals(before + 1, p.endsToldByAlice)
        }

    /** A second connection reads the addresses, and one comes before it listens. The monitor is told of it once, for all of them. */
    @Test
    fun aChangeWhileAConnectionBeginsToListenIsNotLost() =
        sessionTest {
            val monitor = Monitor()
            val one = sharedMonitor(monitor, backgroundScope)
            connected { WatchedNetwork.By(one) }
            val more = listOf(on(ALICE), on("10.0.0.77"))
            val reads =
                object : NetworkMonitor by one {
                    override fun interfaces() = one.interfaces().also { monitor.has.value = more }
                }
            val second = connected { WatchedNetwork.By(reads) }
            delay(1.seconds)
            assertIs<NegotiationNeed.Needed>(second.alice.negotiationNeeded.value)
        }

    /** Android counts callbacks, and a monitor tells one listener of each change. */
    @Test
    fun anyNumberOfConnectionsListenAsOne() =
        sessionTest {
            val monitor = Monitor()
            val one = sharedMonitor(monitor, backgroundScope)
            val heard = List(5) { async { one.changes.take(2).toList() } }
            delay(1)
            assertEquals(1, monitor.listeners)
            monitor.has.value = listOf(on(BOB))
            delay(1)
            monitor.has.value = emptyList()
            for (each in heard.awaitAll()) assertEquals(listOf(listOf(on(BOB)), emptyList()), each)
            delay(1)
            assertEquals(0, monitor.listeners, "nobody is left")
            val later = async { one.changes.first() }
            delay(1)
            monitor.has.value = listOf(on(ALICE))
            assertEquals(listOf(on(ALICE)), later.await())
            assertEquals(2, monitor.registered)
        }

    /** The same through the entry an application has: the system's monitor, and one that it names itself. */
    @Test
    fun allConnectionsOfAWebRtcListenAsOne() =
        sessionTest {
            for (named in listOf(false, true)) {
                val monitor = Monitor()
                val net = testNet()
                val config =
                    WebRtcConfig
                        .Builder()
                        .apply { ownStack { if (named) iceRestart = IceRestartPolicy.OnNetworkChange(monitor) } }
                        .build()
                val stack =
                    OwnStack(config, net, { if (named) WatchedNetwork.None else WatchedNetwork.By(monitor) }) { _, _, _ ->
                        GenerationalGathering(ALICE, 4000)
                    }
                val connections = List(3) { stack.peerConnection(backgroundScope, emptyList()) }
                for (one in connections) {
                    one.createDataChannel("chat").orFail()
                    one.setLocalDescription().orFail()
                }
                delay(1.seconds)
                assertEquals(1, monitor.listeners, "named by the application: $named")
                for (one in connections) one.close()
                delay(1.seconds)
                assertEquals(0, monitor.listeners)
            }
        }

    @Test
    fun whatTheMonitorThrowsIsToldToEachAndBreaksNothing() =
        sessionTest {
            val broken =
                object : NetworkMonitor {
                    override fun interfaces() = emptyList<LocalInterface>()

                    override val changes: Flow<List<LocalInterface>> get() = error("no permission")
                }
            val one = sharedMonitor(broken, backgroundScope)
            val told = List(2) { async { assertFailsWith<IllegalStateException> { one.changes.first() }.message } }
            assertEquals(listOf<String?>("no permission", "no permission"), told.awaitAll())
            backgroundScope.launch { } // and the scope goes on
        }

    private companion object {
        fun on(ip: String) = LocalInterface(NetworkId(ip), addressOf(ip, 0))
    }
}

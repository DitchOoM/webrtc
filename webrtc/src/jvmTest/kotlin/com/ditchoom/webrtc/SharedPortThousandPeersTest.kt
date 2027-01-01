package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.managed
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.datagramsim.VirtualPort
import com.ditchoom.webrtc.ice.SharedPortNetwork
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A thousand clients at one port at the same time, on the test's clock: each has its own connection, and nothing of any stays. */
class SharedPortThousandPeersTest {
    @Test
    fun aThousandPeersAreOnOnePort() =
        sessionTest(300.seconds) {
            // Each of the thousand ends has that much memory, and only the loops a datagram is for are woken by it.
            val net = testNet(BufferFactory.managed(), slots = 64, wakes = VirtualIceNetwork.Wakes.Addressed)
            val port = VirtualPort(net, addressOf("203.0.113.1", 443), BufferFactory.Default)
            val network = SharedPortNetwork(net, port, BufferFactory.Default, backgroundScope.coroutineContext)
            untilTheEnd().coroutineContext.job.invokeOnCompletion { network.close() }

            class Pair(
                val near: NativePeerConnection,
                val far: NativePeerConnection,
                val channel: DataChannel,
            )
            val pairs =
                List(PEERS) { i ->
                    val far = session(backgroundScope, network, hostAt("203.0.113.1", 443))
                    val near = session(backgroundScope, net, hostAt("10.${i / 250}.0.${i % 250 + 1}", 5000))
                    val hearing =
                        listOf(
                            backgroundScope.launch { far.hearAll(near.localIceCandidates) },
                            backgroundScope.launch { near.hearAll(far.localIceCandidates) },
                        )
                    backgroundScope.launch {
                        far.incomingDataChannels.receiveAsFlow().collect { c -> backgroundScope.launch { runCatching { c.echoAll() } } }
                    }
                    val channel = near.createDataChannel("chat").orFail()
                    near.offerTo(far)
                    far.answerTo(near)
                    assertEquals("first $i", TwoPeers.echo(channel, "first $i"))
                    hearing.forEach { it.cancel() }
                    Pair(near, far, channel)
                }
            assertEquals(PEERS, network.nameCount)
            assertTrue(network.routeCount >= 2 * PEERS, "a name and an address each: ${network.routeCount}")
            // All at once, so that they wait for each other's room.
            for ((i, pair) in pairs.withIndex()) pair.channel.send("again $i").orFail()
            for ((i, pair) in pairs.withIndex()) assertEquals("again $i", pair.channel.nextText())
            assertEquals(1, net.sessionEnds.count { it.port.toInt() == 443 })
            val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }.memoryUsed
            println(
                "$PEERS peers: $direct bytes of direct memory for both sides, ${network.slotCount} slots of memory, ${network.overflowed} datagrams without room, ${network.strangers} nobody's",
            )
            for (pair in pairs) {
                pair.near.close()
                pair.far.close()
            }
            testScheduler.advanceTimeBy(5.seconds)
            assertEquals(0, network.routeCount)
            assertEquals(network.slotCount, network.spareSlotCount)
        }

    private companion object {
        const val PEERS = 1_000
    }
}

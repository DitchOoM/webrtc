package com.ditchoom.webrtc

import com.ditchoom.datagramsim.NarrowRoute
import com.ditchoom.webrtc.sctp.association.PathMtuPolicy
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import com.ditchoom.webrtc.sctp.datachannel.DataChannelPayload
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A router between the two takes less than their own links do. A probe that is cut there and put together again says that the way takes what
 * it does not, so a session that measures (RFC 8899) forbids it, and one that does not measure allows it, as its sizes are only assumed.
 */
class PathMtuOverNarrowRouteTest {
    /** Connects two peers behind such a router, sends [MESSAGE] when they have had time to measure, and returns alice's way. */
    private suspend fun TestScope.sizesWith(
        policy: PathMtuPolicy,
        limit: Int,
    ): NarrowRoute {
        val net = testNet()
        val ways = List(2) { NarrowRoute(net, limit) }
        val config = PeerConnectionConfig.Default.withSctp(SctpConfig(pathMtu = policy))
        val alice = NativePeerConnection(backgroundScope, ways[0], GenerationalGathering(ALICE, 4000), config = config)
        val bob = NativePeerConnection(backgroundScope, ways[1], GenerationalGathering(BOB, 5000), config = config)
        val p = TwoPeers(backgroundScope, net, alice, bob)
        val channel = alice.createDataChannel(DataChannelConfig(label = "large"))
        p.negotiate()
        TwoPeers.connected(alice)
        delay(60_000)
        ways[0].through.clear()
        val before = ways[0].cut
        backgroundScope.launch { channel.send(DataChannelPayload.Text(MESSAGE)) }
        assertEquals(
            MESSAGE.length,
            channel
                .receive()
                .first()
                .contentAsString()
                .length,
        )
        assertTrue(ways[0].through.max() <= limit || ways[0].cut > before)
        return ways[0]
    }

    @Test
    fun aSessionThatMeasuresFindsWhatTheWayTakes() =
        runTest {
            val way = sizesWith(PathMtuPolicy.Discover(), LIMIT)
            assertEquals(0, way.cut, "nothing is cut on the way")
            assertTrue(way.lost > 0, "it has tried more than the way takes")
            assertTrue(way.through.max() in LIMIT - 100..LIMIT, "and uses nearly all of it: ${way.through.max()}")
        }

    @Test
    fun aSessionThatDoesNotMeasureGetsThroughANarrowerWay() =
        runTest {
            val way = sizesWith(PathMtuPolicy.Fixed, limit = 600)
            assertTrue(way.cut > 0)
            assertEquals(0, way.lost)
        }

    private companion object {
        /** Less than the 1200 bytes the virtual links take themselves. */
        const val LIMIT = 1000
        val MESSAGE = "m".repeat(20_000)
    }
}

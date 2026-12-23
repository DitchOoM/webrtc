@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.LeakTrackingFactory
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.TurnFailure
import com.ditchoom.webrtc.ice.TurnMachine
import com.ditchoom.webrtc.ice.TurnState
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 486 Allocation Quota Reached (RFC 8656 section 7.2): the refusal of a server whose user has spent its allocations. It is an answer,
 * carried to the caller with the server's own code, and it leaves the first allocation and every buffer alone.
 */
class TurnQuotaOverVirtualNetTest {
    private val tracked = LeakTrackingFactory()
    private val netFactory = BufferFactory.Default
    private val serverEnd = PeerKey.v4(3478, 0x0A000009L)
    private val relay0 = PeerKey.v4(50000, 0x0A000009L)
    private val relay1 = PeerKey.v4(50001, 0x0A000009L)
    private val firstClient = PeerKey.v4(4000, 0x0A000001L)
    private val secondClient = PeerKey.v4(4000, 0x0A000002L)

    private fun machine(
        local: PeerKey,
        seed: Int,
    ) = TurnMachine(PayloadPeer(local, serverEnd), local, serverEnd, "alice", "secret", tracked, Random(seed))

    @Test
    fun aSecondAllocationIsRefused486AndTheCodeReachesTheCallerWhileTheFirstStands() = refusal(signed = true)

    /** An unsigned refusal may be anybody's, so the server is asked twice more for a better answer. Then it counts. */
    @Test
    fun aRefusalTheServerDoesNotSignCountsAfterAWhile() = refusal(signed = false)

    private fun refusal(signed: Boolean) {
        val net = VirtualDatagramNet(netFactory, latencyNanos = 5 * MS)
        val server =
            TurnServerMachine(
                serverEnd,
                listOf(relay0, relay1),
                netFactory,
                mapOf("alice" to "secret"),
                quota = TurnServerMachine.AllocationQuota.PerUser(1),
            ).also { it.signsRefusals = signed }
        val serverHost =
            DatagramHost(server, netFactory).also {
                it.add(serverEnd, net.link(serverEnd))
                it.add(relay0, net.link(relay0))
                it.add(relay1, net.link(relay1))
            }
        val first = machine(firstClient, 1)
        val second = machine(secondClient, 2)
        val firstHost = DatagramHost(first, tracked).also { it.add(firstClient, net.link(firstClient)) }
        val secondHost = DatagramHost(second, tracked).also { it.add(secondClient, net.link(secondClient)) }
        val hosts = listOf(firstHost, secondHost, serverHost)

        first.allocate()
        assertTrue(
            net.run(hosts, limit = Nanos(60_000 * MS)) {
                first.state is TurnState.Allocated
            },
            "the first allocation is granted: ${first.state}",
        )
        second.allocate()
        assertTrue(net.run(hosts, limit = Nanos(net.now.raw + 60_000 * MS)) { second.state is TurnState.Failed }, "state ${second.state}")

        val refused = assertIs<TurnFailure.Rejected>((second.state as TurnState.Failed).why)
        assertEquals(486, refused.error.code, "the server's own code reaches the caller")
        assertEquals(if (signed) 1 else 3, server.quotaRefusals, "how often the server was asked before its refusal counted")
        assertEquals(1, server.allocationsMade)
        assertEquals(1, server.live)
        assertTrue(first.state is TurnState.Allocated, "the first allocation is untouched")

        firstHost.close(net.now)
        secondHost.close(net.now)
        first.free()
        second.free()
        tracked.assertNoLeaks("a quota-refused allocation")
        tracked.assertPoolDrained("a quota-refused allocation")
    }
}

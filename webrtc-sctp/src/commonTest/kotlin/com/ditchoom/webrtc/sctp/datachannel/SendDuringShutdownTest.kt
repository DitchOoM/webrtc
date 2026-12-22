@file:OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.association.SctpAssociationState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * An association that is shutting down takes no new data (RFC 4960 section 9.2). The sender has to learn that: a `send` that
 * returns without an error says that the message is on its way.
 */
class SendDuringShutdownTest {
    private class Peers(
        val client: SctpDataChannelStack,
        val server: SctpDataChannelStack,
    )

    private fun TestScope.peers(seed: Long): Peers {
        val clock = { Instant.fromEpochSeconds(0) + testScheduler.currentTime.milliseconds }
        val transports = MemoryTransportPair(backgroundScope, seed = seed)
        val client = SctpDataChannelStack(transports.clientTransport, backgroundScope, clock, SctpRole.Client, random = Random(seed))
        val server = SctpDataChannelStack(transports.serverTransport, backgroundScope, clock, SctpRole.Server, random = Random(seed + 1))
        client.start()
        server.start()
        return Peers(client, server)
    }

    @Test
    fun a_send_after_our_own_shutdown_request_fails() =
        runTest {
            val p = peers(seed = 41)
            val channel = p.client.open(DataChannelConfig(label = "late"))
            p.server.acceptBidirectional()

            p.client.shutdown()
            assertFailsWith<SctpClosedException> { withTimeout(60.seconds) { channel.send(DataChannelPayload.Text("late")) } }
        }

    @Test
    fun a_send_after_the_peer_closed_the_association_fails() =
        runTest {
            val p = peers(seed = 42)
            p.client.open(DataChannelConfig(label = "late"))
            val ofServer = p.server.acceptBidirectional()

            p.client.shutdown()
            withTimeout(60.seconds) { p.server.state.first { it == SctpAssociationState.Closed } }
            assertFailsWith<SctpClosedException> { withTimeout(60.seconds) { ofServer.send(DataChannelPayload.Text("late")) } }
        }
}

@file:OptIn(ExperimentalTime::class, ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** RFC 8445 section 7.3.1.4: a check that arrives from the peer triggers one of ours, also while an older one is waiting. */
class IceTriggeredCheckTest {
    private val start = Instant.fromEpochSeconds(0)

    private class Flying(
        val to: IceAgent,
        val on: TransportAddress,
        val from: TransportAddress,
        val data: ReadBuffer,
    )

    /**
     * The answers to the nomination are lost for four seconds, so the nominating check has backed off to its next try at
     * 7.5 s. The nominated peer already holds the pair and sends its first consent check after 4 to 6 s: the path works again,
     * and the nomination completes there and then.
     */
    @Test
    fun a_check_from_the_peer_repeats_a_nomination_that_has_backed_off() {
        val alice = IceAgent(IceRole.Controlling, Random(1), IceConfig())
        val bob = IceAgent(IceRole.Controlled, Random(2), IceConfig())
        val aliceAt = address("10.0.0.1", 4000)
        val bobAt = address("10.0.0.2", 5000)
        val flying = ArrayDeque<Flying>()
        var now = start
        var answersToAlice = 0
        var peerCheckAt: Instant? = null

        fun ship(
            from: IceAgent,
            outputs: List<IceOutput>,
        ) {
            for (output in outputs.filterIsInstance<IceOutput.Transmit>()) {
                val toAlice = from === bob
                val kind = (StunMessage.decode(output.data.slice()) as StunDecodeResult.Success).message.messageType.stunClass
                if (toAlice && kind == StunClass.SuccessResponse && answersToAlice++ > 0 && now - start < 4.seconds) continue
                if (toAlice && kind == StunClass.Request && now - start >= 4.seconds && peerCheckAt == null) peerCheckAt = now
                flying += if (toAlice) Flying(alice, aliceAt, bobAt, output.data) else Flying(bob, bobAt, aliceAt, output.data)
            }
        }

        ship(alice, alice.handle(IceEvent.AddLocalCandidate(IceCandidate.host(aliceAt)), now))
        ship(bob, bob.handle(IceEvent.AddLocalCandidate(IceCandidate.host(bobAt)), now))
        ship(alice, alice.handle(IceEvent.SetRemoteCredentials(bob.localCredentials), now))
        ship(bob, bob.handle(IceEvent.SetRemoteCredentials(alice.localCredentials), now))
        ship(alice, alice.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(bobAt)), now))
        ship(bob, bob.handle(IceEvent.AddRemoteCandidate(IceCandidate.host(aliceAt)), now))
        while (alice.path !is IcePath.Nominated) {
            while (flying.isNotEmpty()) {
                flying.removeFirst().let {
                    ship(
                        it.to,
                        it.to.handle(IceEvent.DatagramReceived(it.on, it.from, it.data), now),
                    )
                }
            }
            if (alice.path is IcePath.Nominated) break
            now = listOfNotNull(alice.nextDeadline(now), bob.nextDeadline(now)).min()
            assertTrue(now - start < 30.seconds, "nominated in time")
            for (agent in listOf(alice, bob)) {
                if (agent.nextDeadline(now)?.let { it <= now } ==
                    true
                ) {
                    ship(agent, agent.handle(IceEvent.TimerFired, now))
                }
            }
        }
        assertEquals(peerCheckAt, now, "nominated with the peer's first check after the loss")
        alice.close()
        bob.close()
    }

    private fun address(
        ip: String,
        port: Int,
    ): TransportAddress = SocketAddress.ofLiteral(ip, port).toTransportAddress()
}

package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.VirtualIceNetwork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** How long [PeerConnection.close] takes, over a way of 10 ms in each direction. */
class CloseTimeTest {
    private fun closing(before: suspend (DataChannel) -> Unit): Long {
        var took = -1L
        runTest {
            val net =
                VirtualIceNetwork(BufferFactory.Default, latencyNanos = 10_000_000, outside = backgroundScope) {
                    currentTime *
                        1_000_000
                }
            val alice = NativePeerConnection(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            val bob = NativePeerConnection(backgroundScope, net, GenerationalGathering(BOB, 5000))
            backgroundScope.launch { bob.hearAll(alice.localIceCandidates) { true } }
            backgroundScope.launch { alice.hearAll(bob.localIceCandidates) }
            backgroundScope.launch { bob.incomingDataChannels.receive().receiveEach { } }
            val chat = alice.createDataChannel("chat")
            alice.offerTo(bob)
            bob.answerTo(alice)
            chat.state.first { it is DataChannelState.Open }
            before(chat)
            val begun = currentTime
            alice.close()
            took = currentTime - begun
        }
        return took
    }

    /** SHUTDOWN and its ACK, one round trip. The peer's acknowledgement of the channel is on the way and gets its answer at once. */
    @Test
    fun rightAfterOpeningItWaitsForNoDelayedAcknowledgement() = assertEquals(40, closing { })

    /** The message is acknowledged after one round trip and not after the peer's 200 ms, then SHUTDOWN and its ACK. */
    @Test
    fun rightAfterAMessageItAsksForTheAcknowledgement() =
        assertEquals(
            40,
            closing {
                delay(1_000)
                it.send("bye")
            },
        )

    @Test
    fun whenNothingIsOnTheWayItTakesOneRoundTrip() = assertEquals(20, closing { delay(1_000) })
}

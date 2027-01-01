package com.ditchoom.webrtc

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.VirtualIceNetwork
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlin.test.Test
import kotlin.test.assertEquals

/** How long the first message of a session takes, over a way of 50 ms in each direction. Signalling takes no time. */
class FirstMessageTimeTest {
    private fun arrivals(first: Side): Pair<Long, Long> {
        var there = -1L
        var back = -1L
        sessionTest {
            val net =
                VirtualIceNetwork(BufferFactory.Default, latencyNanos = 50_000_000, outside = backgroundScope) {
                    currentTime *
                        1_000_000
                }
            val alice = session(backgroundScope, net, GenerationalGathering(ALICE, 4000))
            val bob = session(backgroundScope, net, GenerationalGathering(BOB, 5000))
            backgroundScope.launch { bob.hearAll(alice.localIceCandidates) { true } }
            backgroundScope.launch { alice.hearAll(bob.localIceCandidates) }
            alice.createDataChannel("other").orFail()
            val (speaker, listener) = if (first == Side.Here) alice to bob else bob to alice
            val chat = speaker.createDataChannel("chat").orFail()
            launch { chat.send("hello").orFail() }
            val answer = async { chat.nextText().also { back = currentTime } }
            alice.offerTo(bob)
            bob.answerTo(alice)
            var heard = listener.incomingDataChannels.receive()
            if (heard.config.label != "chat") heard = listener.incomingDataChannels.receive()
            assertEquals("hello", heard.nextText())
            there = currentTime
            heard.send("hello yourself").orFail()
            assertEquals("hello yourself", answer.await())
        }
        return there to back
    }

    @Test
    fun theOfferersMessage() = assertEquals(OFFERERS to OFFERERS + 50, arrivals(Side.Here))

    @Test
    fun theAnswerersMessage() = assertEquals(ANSWERERS to ANSWERERS + 50, arrivals(Side.Peer))

    private companion object {
        const val OFFERERS = 400L
        const val ANSWERERS = 350L
    }
}

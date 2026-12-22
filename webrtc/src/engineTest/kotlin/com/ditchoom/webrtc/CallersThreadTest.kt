package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.sctp.datachannel.DataChannelConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The caller may be the main thread. A connection is made without doing anything there, and what its calls do is done elsewhere. */
class CallersThreadTest {
    private class Elsewhere(
        private val on: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        var turns = 0
            private set

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            turns++
            on.dispatch(context, block)
        }
    }

    @Test
    fun makingAConnectionDoesNothingAndEveryCallWorksElsewhere() =
        runTest {
            val elsewhere = Elsewhere(StandardTestDispatcher(testScheduler))
            val net = testNet()
            val network =
                object : IceNetwork by net {
                    override val setup: CoroutineContext get() = elsewhere
                }
            val pc = NativePeerConnection(backgroundScope, network, GenerationalGathering(ALICE, 4000))
            assertFalse(pc.hasBegun)
            val peer = NativePeerConnection(backgroundScope, net, GenerationalGathering(BOB, 5000))
            val calls =
                listOf<Pair<String, suspend () -> Any?>>(
                    "createDataChannel" to { pc.createDataChannel(DataChannelConfig(label = "chat")) },
                    "createOffer" to { pc.createOffer() },
                    "setLocalDescription" to { peer.setRemoteDescription(pc.setLocalDescription()) },
                    "setRemoteDescription" to { pc.setRemoteDescription(peer.setLocalDescription()) },
                    "restartIce" to { pc.restartIce() },
                    "close" to { pc.close() },
                )
            for ((name, call) in calls) {
                val before = elsewhere.turns
                call()
                assertTrue(elsewhere.turns > before, "$name works on the caller's thread")
            }
            peer.close()
        }
}

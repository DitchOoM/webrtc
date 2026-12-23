package com.ditchoom.webrtc

import com.ditchoom.datagramsim.VirtualLoops
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The scope's thread is held by whoever waits for the close, so nothing that has to happen before its end may ask for that thread. */
class CloseWithoutTheScopesThreadTest {
    private class Holdable(
        private val on: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        private val waiting = ArrayList<Pair<CoroutineContext, Runnable>>()
        private var held = false

        /** What was asked of it while it was held. */
        val asked: List<String> get() = waiting.map { "${it.second}" }

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (held) waiting += context to block else on.dispatch(context, block)
        }

        fun hold() {
            held = true
        }

        fun letGo() {
            held = false
            for ((context, block) in waiting) on.dispatch(context, block)
            waiting.clear()
        }
    }

    private fun closing(names: HostNames) {
        val before = VirtualLoops.turnedBy
        VirtualLoops.turnedBy = VirtualLoops.TurnedBy.Network
        try {
            runTest {
                val net = testNet()
                val main = Holdable(StandardTestDispatcher(testScheduler))
                val scope = CoroutineScope(Job(backgroundScope.coroutineContext.job) + main)

                fun on(
                    ip: String,
                    scope: CoroutineScope,
                ) = webRtcOver(
                    net.hostAt(addressOf(ip, 0).ip),
                    scope,
                    { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ip, 0))) } },
                ) {
                    ownStack { hostNames = names }
                }
                val ours = on(ALICE, scope)
                val alice = ours.peerConnection()
                val bob = on(BOB, backgroundScope).peerConnection()
                backgroundScope.launch { for (c in alice.localIceCandidates) bob.addIceCandidate(c) }
                backgroundScope.launch { for (c in bob.localIceCandidates) alice.addIceCandidate(c) }
                alice.createDataChannel("chat")
                bob.setRemoteDescription(alice.setLocalDescription())
                alice.setRemoteDescription(bob.setLocalDescription())
                alice.awaitConnected()
                testScheduler.runCurrent()
                main.hold()
                val closed = async { ours.close() }
                testScheduler.advanceTimeBy(10.seconds)
                val asked = main.asked
                val done = closed.isCompleted
                main.letGo() // or a failure hangs instead of being told
                assertEquals(emptyList(), asked, "asked of the thread that waits")
                assertTrue(done)
                assertIs<PeerConnectionState.Closed>(alice.connectionState.value)
            }
        } finally {
            VirtualLoops.turnedBy = before
        }
    }

    @Test
    fun withAddresses() = closing(HostNames.ResolvedOnly)

    @Test
    fun withNames() = closing(HostNames.Published)
}

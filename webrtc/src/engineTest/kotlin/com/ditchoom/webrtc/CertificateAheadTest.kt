package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.IceGatheringPolicy
import com.ditchoom.webrtc.ice.IceNetwork
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The certificate of a connection is made from [WebRtc.peerConnection] on, where descriptions are written and beside the application. */
class CertificateAheadTest {
    /** Keeps back what it is given first, until [letGo]. */
    private class HoldingTheFirst(
        private val on: CoroutineDispatcher,
    ) : CoroutineDispatcher() {
        private val held = ArrayList<Pair<CoroutineContext, Runnable>>()
        private var seen = 0

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            if (seen++ == 0) held += context to block else on.dispatch(context, block)
        }

        val holds: Int get() = held.size

        fun letGo() {
            for ((context, block) in held) on.dispatch(context, block)
            held.clear()
        }
    }

    private class World(
        test: TestScope,
        scope: CoroutineScope = test.backgroundScope,
    ) {
        val setup = HoldingTheFirst(StandardTestDispatcher(test.testScheduler))
        val memory = LeakTrackingFactory()
        private val net = test.testNet()
        private val network =
            object : IceNetwork by net {
                override val setup: CoroutineContext get() = this@World.setup
            }
        val webRtc =
            webRtcIn(network, scope, { _, _, _ -> IceGatheringPolicy { GatherPlan(listOf(addressOf(ALICE, 4000))) } }) {
                ownStack { bufferFactory = memory }
            }
    }

    @Test
    fun onlyTheDescriptionWaitsForIt() =
        sessionTest {
            val world = World(this)
            val pc = world.webRtc.peerConnection().orFail()
            assertEquals(1, world.setup.holds, "begun, and not on the caller's thread")
            pc.createDataChannel("chat").orFail()
            val offer = async { pc.setLocalDescription().orFail() }
            runCurrent()
            assertFalse(offer.isCompleted)
            world.setup.letGo()
            assertTrue("a=fingerprint:sha-256 " in offer.await().sdp)
            pc.close()
            world.memory.assertNoLeaks("the connection's memory")
        }

    @Test
    fun aConnectionThatIsNeverUsedGivesItBack() =
        sessionTest {
            val world = World(this)
            val pc = world.webRtc.peerConnection().orFail()
            val closing = async { pc.close() }
            runCurrent()
            assertFalse(closing.isCompleted, "there is a key on its way")
            world.setup.letGo()
            closing.await()
            assertTrue(world.memory.allocations > 0, "it was made")
            world.memory.assertNoLeaks("the connection's memory")
        }

    @Test
    fun soDoesOneWhoseScopeEndsBeforeItIsMade() =
        sessionTest {
            val job = Job(backgroundScope.coroutineContext.job)
            val world = World(this, backgroundScope + job)
            world.webRtc.peerConnection()
            job.cancel()
            runCurrent()
            assertFalse(job.isCompleted, "there is a key on its way")
            world.setup.letGo()
            job.join()
            assertTrue(world.memory.allocations > 0, "it was made")
            world.memory.assertNoLeaks("the connection's memory")
        }
}

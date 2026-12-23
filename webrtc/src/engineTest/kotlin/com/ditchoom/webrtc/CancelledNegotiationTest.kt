package com.ditchoom.webrtc

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One rule: a call that did not return has done nothing, and one that did something has returned what it did. */
class CancelledNegotiationTest {
    /** Cancelled before the first step of the scheduler, after the first, and so on, until it is too late. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aDescriptionThatWasAppliedIsReturnedWheneverItsCallerIsCancelled() =
        runTest {
            val outcomes = HashSet<Boolean>()
            for (steps in 0..40) {
                val pc = NativePeerConnection(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
                pc.createDataChannel("chat")
                var returned: Description? = null
                val asking = launch(start = CoroutineStart.UNDISPATCHED) { returned = pc.setLocalDescription() }
                repeat(steps) { yield() }
                asking.cancel()
                asking.join()
                val negotiation = pc.negotiation.value
                assertEquals((negotiation as? Negotiation.HaveLocalOffer)?.offer, returned, "after $steps steps")
                outcomes += returned != null
                pc.close()
            }
            assertTrue(true in outcomes)
        }

    /** While another call has the turn nothing has begun, and a cancellation is one. */
    @Test
    fun aCallThatWaitsForItsTurnDoesNothingWhenItIsCancelled() =
        runTest {
            val pc = NativePeerConnection(backgroundScope, testNet(), GenerationalGathering(ALICE, 4000))
            val first = launch { pc.setLocalDescription() }
            var returned: Description? = null
            val second = launch { returned = pc.setLocalDescription() }
            second.cancel()
            second.join()
            first.join()
            assertEquals(null, returned)
        }

    @Test
    fun aRemoteDescriptionThatWasAppliedReturnsAsWell() =
        runTest {
            val p = TwoPeers(backgroundScope, testNet())
            val offer = p.alice.setLocalDescription()
            var returned = false
            val applying =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    p.bob.setRemoteDescription(offer)
                    returned = true
                }
            applying.cancel()
            applying.join()
            assertEquals(returned, p.bob.negotiation.value is Negotiation.HaveRemoteOffer)
        }
}

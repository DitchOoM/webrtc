@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Says to senders that nothing can be sent now, and why. No sender may wait for an answer that is not coming, and none may be told that its
 * message was not sent when it was. That takes an order on both sides:
 *
 * - the loop calls [begin] and *then* turns away what is in its queue;
 * - a sender puts its message into the queue and *then* calls [turnAway].
 *
 * So either the loop finds the message or the sender finds the reason. Where both do, and where the stall is over meanwhile and the loop sends
 * the message after all, the [MessageClaim] decides.
 */
internal class Stall {
    private sealed interface State {
        data object None : State

        class Because(
            val why: Throwable,
        ) : State
    }

    private val state = AtomicReference<State>(State.None)

    fun begin(why: Throwable) = state.store(State.Because(why))

    fun end() = state.store(State.None)

    /** Throws the reason, unless the loop has the message already: then the loop answers. */
    fun turnAway(claim: MessageClaim) {
        val now = state.load()
        if (now is State.Because && claim.take()) throw now.why
    }
}

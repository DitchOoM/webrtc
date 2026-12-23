package com.ditchoom.webrtc

import kotlinx.coroutines.channels.Channel

/**
 * The data channels asked for before the peer was verified, in the order they were asked for. Each is opened by [bindTo] or told by
 * [end] that it never will be, also one that is on its way between the two.
 */
internal class WaitingChannels {
    private var end: ConnectionEnd = ConnectionEnd.Closed(Side.Here)
    private val waiting = Channel<SessionChannel>(Channel.UNLIMITED, onUndeliveredElement = { it.connectionOver(end) })

    fun add(channel: SessionChannel) {
        if (waiting.trySend(channel).isFailure) channel.connectionOver(end)
    }

    /** Opens on [wire] what waits and what still comes, until [end]. */
    suspend fun bindTo(wire: ChannelsOnWire) {
        while (true) (waiting.receiveCatching().getOrNull() ?: return).open(wire)
    }

    /** [end] is written before the queue is closed, so whoever finds it closed finds the reason as well. */
    fun end(end: ConnectionEnd) {
        this.end = end
        waiting.cancel()
    }
}

@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.webrtc.sctp.StreamId
import com.ditchoom.webrtc.sctp.association.DeliveryReceipt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The machine as its channels know it, from any thread. After its end they no longer hold it: a channel with unread messages may stay for long. */
internal class MachineDoor(
    machine: DataChannelMachine,
) {
    private sealed interface Behind {
        class Running(
            val machine: DataChannelMachine,
        ) : Behind

        data object Nobody : Behind
    }

    private val behind = AtomicReference<Behind>(Behind.Running(machine))

    fun shut() = behind.store(Behind.Nobody)

    fun credit(receipt: DeliveryReceipt) =
        when (val b = behind.load()) {
            is Behind.Running -> b.machine.creditDelivery(receipt)
            Behind.Nobody -> Unit // the window has gone with the machine
        }

    fun closeChannel(streamId: StreamId) =
        when (val b = behind.load()) {
            is Behind.Running -> b.machine.closeChannel(streamId)
            Behind.Nobody -> Unit
        }

    suspend fun send(
        channel: DataChannelConnection,
        message: DataChannelPayload,
    ) = when (val b = behind.load()) {
        is Behind.Running -> b.machine.sendMessage(channel, message)
        Behind.Nobody -> throw channel.closedException()
    }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Put

/** The standard number of slots, which hold everything the protocols here send, and nothing of what [Oversizer] does. */
internal val NARROW_SLOTS: HostOptions = HostOptions.Default.withSlots(DatagramSlots.of(16, 1300.bytes))

/** Sends datagrams that are larger than the receiver's memory for one ([NARROW_SLOTS]), from [end]. */
internal class Oversizer(
    net: VirtualDatagramNet,
    end: PeerKey,
) {
    private val link = net.link(end).also { it.changeRoute(SIZE) }
    private val outbox = DatagramOutbox(link, BufferFactory.Default, 8, SIZE)
    private val payload =
        BufferFactory.Default.allocate(SIZE.bytes).also { b ->
            repeat(SIZE) { b.writeByte(0x17) }
            b.resetForRead()
        }

    /** Eight of them to [to], which arrive like any other datagram. */
    fun sendTo(to: PeerKey) {
        repeat(8) {
            check(outbox.put(to, link.local, payload) != Put.Full)
            payload.position(0)
        }
        check(link.send(outbox) is SendResult.Took)
        outbox.consume(outbox.count)
    }

    private companion object {
        const val SIZE = 1400
    }
}

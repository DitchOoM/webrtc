@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.KernelArrival
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toTransportAddress

/**
 * An [IceNetwork] that writes down, for every end opened through it, where each datagram that arrived came from and what kind each one
 * sent was. A test that must say "this peer is only ever shown address X" reads [sources] instead of trusting what the peer reports about
 * itself.
 */
internal class TappedIceNetwork(
    private val under: IceNetwork,
) : IceNetwork {
    /** The remote address of every datagram received on any end opened here, in arrival order. */
    val sources = ArrayList<TransportAddress>()

    /** How many of the datagrams sent from any end opened here were DTLS records, by their first byte (RFC 7983). */
    var recordsSent = 0
        private set

    override fun enter(): LoopNetwork = TappedLoop(under.enter())

    private inner class TappedLoop(
        private val inner: LoopNetwork,
    ) : LoopNetwork by inner {
        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened =
            when (val opened = inner.open(at, fragmentation)) {
                is EndOpened.Opened -> EndOpened.Opened(opened.local, TappedEnd(opened.link))
                is EndOpened.Refused -> opened
            }
    }

    private inner class TappedEnd(
        private val link: DatagramLink,
    ) : DatagramLink by link {
        override fun send(records: SendRecords): SendResult {
            val memory = records.memory
            val limit = memory.limit()
            memory.setLimit(memory.capacity)
            for (i in 0 until records.count) {
                if (records.length(i) > 0 && memory.get(records.offset(i)).toInt() in DTLS_RECORD) recordsSent++
            }
            memory.setLimit(limit)
            return link.send(records)
        }

        override fun receive(into: ReceiveRecords): ReceiveResult =
            link.receive(
                object : ReceiveRecords by into {
                    override fun fill(
                        index: Int,
                        offset: Int,
                        length: Int,
                        peer: PeerKey,
                        arrivedOn: PeerKey,
                        mark: Ecn,
                        arrival: KernelArrival,
                        hopLimit: HopLimit,
                    ) {
                        sources += peer.toTransportAddress()
                        into.fill(index, offset, length, peer, arrivedOn, mark, arrival, hopLimit)
                    }
                },
            )
    }

    private companion object {
        val DTLS_RECORD = 20..63
    }
}

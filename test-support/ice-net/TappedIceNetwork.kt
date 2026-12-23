@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.PeerFamily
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
import com.ditchoom.webrtc.ice.ParkedLoop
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

    override fun enter(): LoopNetwork = under.enter().wrapping { TappedLoop(it) }

    private inner class TappedLoop(
        private val inner: ParkedLoop,
    ) : ParkedLoop by inner {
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
                    override fun from(
                        index: Int,
                        family: PeerFamily,
                        port: Int,
                        hi: Long,
                        lo: Long,
                        scope: Int,
                    ) {
                        val sender = if (family == PeerFamily.V4) PeerKey.v4(port, lo) else PeerKey.v6(port, hi, lo, scope)
                        sources += sender.toTransportAddress()
                        into.from(index, family, port, hi, lo, scope)
                    }
                },
            )
    }

    private companion object {
        val DTLS_RECORD = 20..63
    }
}

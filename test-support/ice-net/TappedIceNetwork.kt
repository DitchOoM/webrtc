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
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toTransportAddress

/**
 * An [IceNetwork] that writes down, for every end opened through it, where each datagram that arrived came from. A test that must
 * say "this peer is only ever shown address X" reads [sources] instead of trusting what the peer reports about itself.
 */
internal class TappedIceNetwork(
    private val under: IceNetwork,
) : IceNetwork {
    /** The remote address of every datagram received on any end opened here, in arrival order. */
    val sources = ArrayList<TransportAddress>()

    override fun enter(): LoopNetwork = TappedLoop(under.enter())

    private inner class TappedLoop(
        private val inner: LoopNetwork,
    ) : LoopNetwork by inner {
        override fun open(at: TransportAddress): EndOpened =
            when (val opened = inner.open(at)) {
                is EndOpened.Opened -> EndOpened.Opened(opened.local, TappedEnd(opened.link))
                is EndOpened.Refused -> opened
            }
    }

    private inner class TappedEnd(
        private val link: DatagramLink,
    ) : DatagramLink by link {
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
}

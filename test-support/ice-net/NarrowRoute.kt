@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.stun.TransportAddress

/**
 * An [IceNetwork] behind a router whose way out takes datagrams of [limit] bytes. A larger one is cut there and put together again by the
 * receiver, so it arrives whole, unless its end forbids that: then it is lost, and nobody is told. That is what a router does with the
 * don't-fragment bit of IPv4 and with every datagram of IPv6 when its answer is filtered.
 */
internal class NarrowRoute(
    private val under: IceNetwork,
    private val limit: Int,
) : IceNetwork {
    /** The size of each datagram that got through, in order. */
    val through = ArrayList<Int>()

    /** How many of them were cut on the way. */
    var cut = 0
        private set

    /** How many were lost for their size. */
    var lost = 0
        private set

    override fun enter(): LoopNetwork = under.enter().wrapping { Loop(it) }

    private inner class Loop(
        private val inner: ParkedLoop,
    ) : ParkedLoop by inner {
        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened =
            when (val opened = inner.open(at, fragmentation)) {
                is EndOpened.Opened -> EndOpened.Opened(opened.local, End(opened.link, fragmentation))
                is EndOpened.Refused -> opened
            }
    }

    private inner class End(
        private val link: DatagramLink,
        private val fragmentation: EndFragmentation,
    ) : DatagramLink by link {
        override fun send(records: SendRecords): SendResult {
            val large = (0 until records.count).filter { records.length(it) > limit && fragmentation == EndFragmentation.Forbidden }.toSet()
            for (i in 0 until records.count) {
                when {
                    i in large -> lost++
                    else -> {
                        through += records.length(i)
                        if (records.length(i) > limit) cut++
                    }
                }
            }
            return link.send(Without(records, large))
        }
    }

    /** [all], where those of [lost] go to nobody. The sender is told that they were sent. */
    private class Without(
        private val all: SendRecords,
        private val lost: Set<Int>,
    ) : SendRecords by all {
        override fun target(index: Int): PeerKey = if (index in lost) PeerKey.Unknown else all.target(index)

        override fun settle(
            index: Int,
            outcome: RecordOutcome,
        ) = all.settle(index, if (index in lost) RecordOutcome.Sent else outcome)
    }
}

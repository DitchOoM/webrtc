@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put

/**
 * The simplest machine above a link: sends the datagrams queued with [send] to [peer] and records what arrives, with when. It
 * also records every [PathEpoch] and payload limit it saw at a flush, so a test can say what the layer below showed it.
 */
internal class PayloadPeer(
    private val local: PeerKey,
    private val peer: PeerKey,
) : DatagramMachine {
    class Arrival(
        val bytes: ByteArray,
        val at: Nanos,
    )

    private val queued = ArrayDeque<ByteArray>()
    val received = ArrayList<Arrival>()
    val epochs = ArrayList<PathEpoch>()
    val limits = ArrayList<Int>()
    val refusals = ArrayList<DatagramRefusal>()
    val losses = ArrayList<DatagramRefusal.LinkRefusal>()
    val lost: Boolean get() = losses.isNotEmpty()

    /** What the layer below said of its path, each time it said that it is ready. */
    val ready = ArrayList<LinkInfo>()
    var cuts = 0
        private set

    fun send(bytes: ByteArray) {
        queued.addLast(bytes)
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val on = d.on
        val payload = d.payload
        received += Arrival(payload.readByteArray(payload.remaining()).copyOf(), now) // on js the array is the lent memory itself
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) {
        ready += info
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) {
        cuts++
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        refusals += why
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        losses += why
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val epoch = out.pathEpoch(local)
        if (epochs.lastOrNull() != epoch) epochs += epoch
        out.maxPayload(peer, local).fold({ limits += it.toIntOrThrow() }, {})
        while (queued.isNotEmpty()) {
            val next = queued.first()
            val buffer = out.buffer(local)
            if (buffer.remaining() < next.size) break
            buffer.writeBytes(next, 0, next.size)
            if (out.cut(peer) == Put.Full) break
            queued.removeFirst()
        }
        return DatagramWake.Idle
    }
}

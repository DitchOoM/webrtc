@file:OptIn(InternalIoApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.PeerAddress
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.datagram.endpoint
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.HostingLoop
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.ice.SendWay
import com.ditchoom.webrtc.ice.SharedPortChannel
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey

/** A UDP port an application has opened at [at] of a virtual network, or behind a NAT there. Used by the test's one thread. */
internal class VirtualPort(
    network: IceNetwork,
    at: TransportAddress,
    factory: BufferFactory,
) : SharedPortChannel {
    private val loop: ParkedLoop =
        when (val loop = network.enter()) {
            is ParkedLoop -> loop
            is HostedLoop -> loop.parked
            is HostingLoop -> error("a port for tests on the virtual network")
        }
    private val link: DatagramLink = (loop.open(at, EndFragmentation.Allowed) as EndOpened.Opened).link
    private val key = at.toPeerKey()
    private val inbox = DatagramInbox(factory, 1, SLOT)
    private val outbox = DatagramOutbox(link, factory, 1, SLOT)
    private val lender = DatagramLender()
    private var state = State.Open

    private enum class State { Open, Closed }

    override val local: SocketAddress = (key.endpoint() as PeerAddress.Endpoint).address
    override val maxPayload: ByteCount = 1200.bytes

    /** The first byte, the length and the target of what was sent, oldest first. */
    class Sent(
        val first: Int,
        val length: Int,
        val to: SocketAddress,
    )

    val sent = ArrayList<Sent>()

    private var listener = DatagramHandler { error("nobody listens at $local") }

    /** [datagram] arrives and says that it comes from [from], which nobody has to be: a source is only a claim. */
    fun arrives(
        from: SocketAddress,
        datagram: ReadBuffer,
    ) {
        lender.lend(datagram, from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, listener)
    }

    /** Hands the next datagram to [handler]. False when the port is closed. */
    suspend fun next(handler: DatagramHandler): Boolean {
        while (state == State.Open) {
            loop.now()
            if (link.receive(inbox) !is ReceiveResult.Got) {
                loop.park(DatagramWake.Idle)
                continue
            }
            val from = (inbox.peer(0).endpoint() as PeerAddress.Endpoint).address
            lender.lend(inbox.view(0), from, Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
            inbox.release()
            return true
        }
        end()
        return false
    }

    private fun end() {
        link.close()
        loop.close()
    }

    override suspend fun receiveEach(each: (ReceivedDatagram) -> Unit) {
        val handler = DatagramHandler { each(it) }
        listener = handler
        try {
            while (next(handler)) Unit
        } finally {
            end()
        }
    }

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        way: SendWay,
    ): DatagramSend {
        if (state == State.Closed) return DatagramSend.Dropped.Closed
        sent += Sent(payload.get(payload.position()).toInt() and 0xFF, payload.remaining(), to)
        outbox.put(PeerKey.of(to), key, payload)
        while (outbox.count > 0) outbox.consume((link.send(outbox) as SendResult.Took).count)
        loop.wake() // it tells the others that something is on its way
        return DatagramSend.Sent
    }

    override fun way(
        from: IpAddress,
        fragmentation: EndFragmentation,
    ): SendWay = SendWay.Default

    override fun detach() {
        state = State.Closed
        loop.wake()
    }

    private companion object {
        const val SLOT = 1500
    }
}

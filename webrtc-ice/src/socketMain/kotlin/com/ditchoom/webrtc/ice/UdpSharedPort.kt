@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.io.datagram.receiveEach
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.AnyPeerDatagramChannel
import com.ditchoom.udp.DatagramCapability
import com.ditchoom.udp.DatagramSendException
import com.ditchoom.udp.DatagramSendOptions
import com.ditchoom.udp.SourceAddress
import com.ditchoom.udp.Support
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toTransportAddress

/** [handle], a part of a port of socket's udp or the whole of one, as a [SharedPortChannel]. */
@InternalIceApi
public class UdpSharedPort(
    private val handle: AnyPeerDatagramChannel,
) : SharedPortChannel {
    private val forbids = handle.capabilities[DatagramCapability.DontFragment] == Support.Present
    private val selects = handle.capabilities[DatagramCapability.SourceAddressSelect] == Support.Present
    override val local: SocketAddress = handle.localAddress

    /** Where cutting cannot be forbidden, whether a large datagram arrives says nothing about the way, so there is none that needs to be cut. */
    override val maxPayload: ByteCount get() = if (forbids) handle.maxPayload else minOf(handle.maxPayload, NEVER_CUT)

    override suspend fun receiveEach(each: (ReceivedDatagram) -> Unit) {
        handle.receiveEach { each(it) }
    }

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        way: SendWay,
    ): DatagramSend =
        try {
            handle.send(to, payload, (way as? Way)?.options ?: DatagramSendOptions.Default)
        } catch (
            // What the system says beside the four drops is about this datagram and this peer.
            @Suppress("SwallowedException") e: DatagramSendException,
        ) {
            DatagramSend.Dropped.PathGone
        }

    override fun way(
        from: IpAddress,
        fragmentation: EndFragmentation,
    ): SendWay {
        val cut = if (forbids && fragmentation == EndFragmentation.Forbidden) Fragmentation.Forbidden else Fragmentation.Allowed
        val options = DatagramSendOptions.Default.withFragmentation(cut)
        return Way(if (selects && from != local.ip) options.withSource(SourceAddress.From(SocketAddress(from, local.port))) else options)
    }

    override fun detach(): Unit = handle.close()

    private class Way(
        val options: DatagramSendOptions,
    ) : SendWay

    private companion object {
        /** What every way takes in one piece (RFC 8200 section 5), less the headers of IPv6 and UDP and room for a tunnel. */
        val NEVER_CUT = 1200.bytes
    }
}

/** The operating system's UDP for everything but the port itself, whose reader has a thread of its own while there is something to read. */
@InternalIceApi
public fun udpSharedPortNetwork(
    channel: SharedPortChannel,
    bufferFactory: BufferFactory,
    addresses: Lazy<HostAddresses>,
): IceNetwork = SharedPortNetwork(UdpIceNetwork(bufferFactory, addresses = addresses), channel, bufferFactory, portReading())

/**
 * As [systemIceGathering], with one port for every session: an end where [local] is bound, or on each address of this host when that is the wildcard.
 * An address that was named is used as it is, also when it is the loopback one.
 */
@InternalIceApi
public fun sharedPortGathering(
    local: SocketAddress,
    addresses: Lazy<HostAddresses>,
    iceServers: List<IceServer>,
    offer: CandidateOffer,
    enumerator: InterfaceEnumerator = systemInterfaceEnumerator(),
    onNotice: (IceGatheringNotice) -> Unit,
): IceGatheringPolicy {
    val system =
        systemIceGathering(addresses, iceServers, offer, enumerator) {
            // The application has named the one address there is an end on, so what the others are for is no news.
            if (it !is IceGatheringNotice.AddressUnusable || local.isWildcard) onNotice(it)
        }
    val port = local.port.number.toUShort()
    return IceGatheringPolicy {
        val plan = system.plan()
        val (hosts, newAddresses) =
            when (val ip = local.ip) {
                is IpAddress.V4 -> if (ip.bits == 0) plan.on(port) { it is com.ditchoom.webrtc.stun.IpAddress.V4 } else local.alone()
                is IpAddress.V6 -> if (ip.hi == 0L && ip.lo == 0L) plan.on(port) { true } else local.alone()
            }
        GatherPlan(
            hosts.map { TransportAddress(it.ip, port) },
            plan.stunServers,
            plan.turnServers,
            plan.offer,
            plan.later,
            newAddresses,
            plan.interfaces,
        )
    }
}

/** An end at each of this host's addresses that the wildcard stands for, now and later. */
private fun GatherPlan.on(
    port: UShort,
    isMeant: (com.ditchoom.webrtc.stun.IpAddress) -> Boolean,
): Pair<List<TransportAddress>, NewAddresses> {
    val each = newAddresses as NewAddresses.GetAnEnd
    return hosts.filter { isMeant(it.ip) } to NewAddresses.GetAnEnd(port) { isMeant(it) && each.isWanted(it) }
}

private val SocketAddress.isWildcard: Boolean
    get() =
        when (val ip = ip) {
            is IpAddress.V4 -> ip.bits == 0
            is IpAddress.V6 -> ip.hi == 0L && ip.lo == 0L
        }

private fun SocketAddress.alone(): Pair<List<TransportAddress>, NewAddresses> = listOf(toEnd()) to NewAddresses.NotUsed

private fun SocketAddress.toEnd(): TransportAddress =
    com.ditchoom.io.datagram.PeerKey
        .of(SocketAddress(ip.withoutZone(), port))
        .toTransportAddress()

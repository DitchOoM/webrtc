@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramInbox
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.LinkCapability
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkInfo
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveBatching
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendBatching
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress

/** How a NAT picks the external address of an outbound datagram (RFC 4787 section 4.1). */
internal enum class NatMapping {
    /** One external port per internal source, whatever the destination (EIM). */
    EndpointIndependent,

    /** One external port per internal source and destination IP address. */
    AddressDependent,

    /** One external port per internal source and destination address and port: symmetric. */
    AddressAndPortDependent,
}

/** Which inbound datagrams a NAT lets through an existing mapping (RFC 4787 section 5). */
internal enum class NatFiltering {
    /** Anyone, once the mapping exists. */
    EndpointIndependent,

    /** Only an IP address the host has sent to. */
    AddressDependent,

    /** Only an address and port the host has sent to. */
    AddressAndPortDependent,
}

/** A NAT's behaviour as two axes of RFC 4787. */
internal class NatProfile(
    val mapping: NatMapping,
    val filtering: NatFiltering,
) {
    companion object {
        /** RFC 3489 "full cone". */
        val FullCone = NatProfile(NatMapping.EndpointIndependent, NatFiltering.EndpointIndependent)

        /** RFC 3489 "address restricted cone". */
        val AddressRestrictedCone = NatProfile(NatMapping.EndpointIndependent, NatFiltering.AddressDependent)

        /** RFC 3489 "port restricted cone". */
        val PortRestrictedCone = NatProfile(NatMapping.EndpointIndependent, NatFiltering.AddressAndPortDependent)

        /** RFC 3489 "symmetric": defeats server-reflexive addresses. */
        val Symmetric = NatProfile(NatMapping.AddressAndPortDependent, NatFiltering.AddressAndPortDependent)
    }
}

/** Whether [ip] is on a private segment (RFC 1918, or unique local v6): one that has no route across the public net. */
internal fun isPrivate(ip: IpAddress): Boolean =
    when (ip) {
        is IpAddress.V4 -> {
            val b = ip.bits
            (b shr 24) == 10u || (b shr 20) == 0xAC1u || (b shr 16) == 0xC0A8u
        }
        is IpAddress.V6 -> (ip.hi shr 57) == 0x7EuL
    }

/**
 * One NAT box in front of private hosts, on [outside] (the public net, a [VirtualIceNetwork]): the hosts that [enter] this site see
 * their private addresses, the net sees [publicIp] and a mapped port. Ports come from a counter, so a run replays. A datagram to
 * a private address never leaves: a private segment has no route to another, and nothing crosses a NAT but through the public net.
 * What arrives at a mapping from a remote the filter does not admit is dropped without a word, as a real NAT drops it.
 *
 * Two hosts behind the same site cannot talk to each other (no hairpin); a test that needs it adds it.
 */
internal class NatSite(
    private val outside: IceNetwork,
    val publicIp: IpAddress,
    val profile: NatProfile,
    private val factory: BufferFactory,
    firstPort: Int = 49_152,
) : IceNetwork {
    private var nextPort = firstPort
    private val inside = HashSet<TransportAddress>()
    private var nextPrivatePort = 30_000

    /** Every external address this NAT ever mapped, in order. */
    val mapped = ArrayList<TransportAddress>()

    override fun enter(): LoopNetwork = outside.enter().wrapping { NatLoop(it) }

    private inner class NatLoop(
        private val outer: ParkedLoop,
    ) : ParkedLoop by outer {
        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened {
            val local = if (at.port.toInt() == 0) TransportAddress(at.ip, (nextPrivatePort++).toUShort()) else at
            if (!inside.add(local)) return EndOpened.Refused(DatagramRefusal.Address.InUse)
            return EndOpened.Opened(local, NatLink(local, outer, fragmentation))
        }
    }

    private class Mapping(
        val external: TransportAddress,
        val link: DatagramLink,
        factory: BufferFactory,
    ) {
        val outbox: DatagramOutbox = DatagramOutbox(link, factory, 16, MTU)
        val permitted = HashSet<String>()
    }

    private inner class NatLink(
        private val local: TransportAddress,
        private val outer: ParkedLoop,
        private val fragmentation: EndFragmentation,
    ) : DatagramLink {
        private val mappings = HashMap<String, Mapping>()
        private val scratch = DatagramInbox(factory, 1, MTU)
        private val localKey = local.toPeerKey()

        override val info: LinkInfo = LinkInfo.Nothing
        override val capability = LinkCapability(SendBatching.Multi(16), ReceiveBatching.Multi(16))
        override val waits: LinkWaits = LinkWaits.Callbacks(LoopWake())
        override val pathEpoch: PathEpoch get() = PathEpoch.First

        override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(MTU)

        private fun mappingFor(to: TransportAddress): Mapping? {
            val key =
                when (profile.mapping) {
                    NatMapping.EndpointIndependent -> "*"
                    NatMapping.AddressDependent -> to.ip.toString()
                    NatMapping.AddressAndPortDependent -> "${to.ip}:${to.port}"
                }
            mappings[key]?.let { return it }
            val opened = outer.open(TransportAddress(publicIp, (nextPort++).toUShort()), fragmentation) as? EndOpened.Opened ?: return null
            mapped += opened.local
            return Mapping(opened.local, opened.link, factory).also { mappings[key] = it }
        }

        private fun filterKey(remote: TransportAddress): String =
            when (profile.filtering) {
                NatFiltering.EndpointIndependent -> "*"
                NatFiltering.AddressDependent -> remote.ip.toString()
                NatFiltering.AddressAndPortDependent -> "${remote.ip}:${remote.port}"
            }

        override fun send(records: SendRecords): SendResult {
            for (i in 0 until records.count) {
                val length = records.length(i)
                if (length > MTU) {
                    records.settle(i, RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.Over(MTU.bytes)))
                    continue
                }
                val to = records.target(i).toTransportAddress()
                if (isPrivate(to.ip)) {
                    records.settle(i, RecordOutcome.Sent) // no route: a NAT drops it
                    continue
                }
                val mapping = mappingFor(to)
                if (mapping == null) {
                    records.settle(i, RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host))
                    continue
                }
                mapping.permitted += filterKey(to)
                val memory = records.memory
                memory.setLimit(memory.capacity)
                memory.position(records.offset(i))
                memory.setLimit(records.offset(i) + length)
                mapping.outbox.put(records.target(i), mapping.external.toPeerKey(), memory)
                memory.setLimit(memory.capacity)
                val took = (mapping.link.send(mapping.outbox) as? SendResult.Took)?.count ?: 0
                mapping.outbox.consume(took)
                records.settle(i, RecordOutcome.Sent)
            }
            return SendResult.Took(records.count)
        }

        override fun receive(into: ReceiveRecords): ReceiveResult {
            var n = 0
            for (mapping in mappings.values) {
                while (n < into.capacity) {
                    val got = mapping.link.receive(scratch)
                    if (got !is ReceiveResult.Got && got !is ReceiveResult.Backlog) break
                    val remote = scratch.peer(0)
                    val admitted =
                        mapping.permitted.isNotEmpty() &&
                            when (profile.filtering) {
                                NatFiltering.EndpointIndependent -> true
                                else -> filterKey(remote.toTransportAddress()) in mapping.permitted
                            }
                    if (admitted) {
                        val length = scratch.length(0)
                        val offset = n * into.slotBytes
                        val view = scratch.view(0)
                        into.memory.setLimit(into.memory.capacity)
                        into.memory.position(offset)
                        into.memory.write(view)
                        into.memory.position(0)
                        into.fill(n, offset, length)
                        into.from(n, remote.family, remote.port, remote.hi, remote.lo, remote.scope)
                        into.arrivedOn(n, localKey.family, localKey.port, localKey.hi, localKey.lo, localKey.scope)
                        n++
                    }
                    scratch.release()
                }
            }
            return if (n == 0) ReceiveResult.Empty else ReceiveResult.Got(n)
        }

        override fun forget(peer: PeerKey) = Unit

        override fun close(): LinkClosed {
            for (mapping in mappings.values) mapping.link.close()
            mappings.clear()
            scratch.free()
            inside -= local
            return LinkClosed.Closed
        }
    }

    private companion object {
        const val MTU = 1200
    }
}

@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.Via
import com.ditchoom.udp.GroupChange
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkGroups
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey

/** The system's index of each interface in [ids], without those that are gone. */
internal expect fun indexesOf(ids: Set<NetworkId>): Map<NetworkId, Via>

/**
 * The membership of one link in [group], on every interface with an address of its family that a candidate can have. An interface with a
 * link-local one alone, as every tunnel has, leads to nobody we could tell of. Loopback counts only on a host that has nothing else: whoever
 * listens on this host hears what leaves by the other interfaces too.
 */
internal class JoinedInterfaces(
    private val group: IpAddress,
    private val groups: LinkGroups,
    private val enumerator: InterfaceEnumerator,
    private val lookUp: (Set<NetworkId>) -> Map<NetworkId, Via> = ::indexesOf,
) : GroupReach {
    private val key = TransportAddress(group, 0u).toPeerKey()
    private var joined: List<Via> = emptyList()

    /** The index of each interface that is there. Asking the system for one takes milliseconds, and this is asked for every question and answer. */
    private var indexes: Map<NetworkId, Via> = emptyMap()
    private var ours: Map<IpAddress, NetworkId> = emptyMap()

    /** Why the last interface that could not be joined was refused. */
    var refusal: DatagramRefusal = DatagramRefusal.Group.NoSuchInterface
        private set

    override fun interfaces(): List<Via> {
        val there =
            when (val snapshot = enumerator.enumerate()) {
                is InterfaceSnapshot.Unavailable -> return joined // not read is not gone
                is InterfaceSnapshot.Enumerated -> snapshot.interfaces.filter { it.address.ip.ipFamily == group.ipFamily }
            }
        ours = there.associate { it.address.ip to it.networkId }
        val names =
            there
                .filterNot { it.address.ip.isLinkLocalV6 }
                .let { usable -> usable.filterNot { it.address.ip.isLoopback }.ifEmpty { usable } }
                .mapTo(LinkedHashSet()) { it.networkId }
        val known = indexes.filterKeys { it in names }
        val new = names - known.keys
        indexes = if (new.isEmpty()) known else known + lookUp(new)
        val wanted = names.mapNotNull { indexes[it] }.distinct()
        val before = joined.toSet()
        for (gone in before - wanted.toSet()) groups.leave(key, gone)
        joined = wanted.filter { it in before || isMember(groups.join(key, it)) }
        return joined
    }

    override fun isThisHost(address: IpAddress): Boolean = address in ours

    override fun interfaceOf(address: IpAddress): Via = ours[address]?.let { indexes[it] } ?: Via.Unknown

    private fun isMember(change: GroupChange): Boolean =
        when (change) {
            GroupChange.Done -> true
            GroupChange.NotAGroupLink -> false
            is GroupChange.Refused -> {
                val already = change.refusal == DatagramRefusal.Group.AlreadyJoined
                if (!already) refusal = change.refusal
                already
            }
        }
}

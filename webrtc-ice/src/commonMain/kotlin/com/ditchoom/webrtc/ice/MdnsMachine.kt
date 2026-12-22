package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.io.datagram.Via
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.time.Duration

/** Told what became of a [MdnsMachine.query], on the loop, once. */
internal fun interface MdnsQueryResult {
    public fun answered(resolution: MdnsResolution)
}

/**
 * mDNS (RFC 6762) for `<uuid>.local` names as a [DatagramMachine] over one group end per address family: it answers for the names
 * of [responder] and asks for the names of others, over the same end, because on a shared port the answer to a question can only be
 * told from a neighbour's announcement by whoever asked.
 */
internal class MdnsMachine(
    private val responder: MdnsResponder,
    private val factory: BufferFactory,
    private val onResponse: (MdnsResponse) -> Unit = {},
) : DatagramMachine {
    private class Send(
        val to: PeerKey,
        val from: PeerKey,
        val message: ReadBuffer,
        val ways: List<Via>,
    ) {
        /** How many of [ways] it has been handed to. */
        var gone = 0
    }

    private class Group(
        val key: PeerKey,
        val reach: GroupReach,
        val interfaces: List<Via>,
        val heardOthers: Boolean,
    )

    private class Query(
        val name: String,
        val type: Int,
        val on: PeerKey,
        val until: Nanos,
        val result: MdnsQueryResult,
    )

    /** Somebody who waits to hear of any other host on [on], until [until]. */
    private class Watch(
        val on: PeerKey,
        val until: Nanos,
        val heard: (Boolean) -> Unit,
    )

    private val watches = ArrayList<Watch>()
    private val groups = HashMap<PeerKey, Group>()
    private val sends = ArrayDeque<Send>()
    private val queries = ArrayList<Query>()

    /**
     * [end] is hosted and hears [group] where [reach] says it does now: the interfaces answered here. Between turns, as every function
     * here.
     */
    public fun joined(
        end: PeerKey,
        group: PeerKey,
        reach: GroupReach,
    ): List<Via> {
        val interfaces = reach.interfaces()
        groups[end] = Group(group, reach, interfaces, heardOthers = groups[end]?.heardOthers ?: false)
        return interfaces
    }

    /** Tells [heard] whether any other host was heard on [end], as soon as one is or when [budget] is spent. */
    public fun watch(
        end: PeerKey,
        budget: Duration,
        now: Nanos,
        heard: (Boolean) -> Unit,
    ) {
        val group = groups[end]
        if (group == null || group.heardOthers) heard(group != null) else watches += Watch(end, now.after(budget), heard)
    }

    private fun tell(
        these: List<Watch>,
        heard: Boolean,
    ) {
        watches.removeAll(these)
        for (w in these) w.heard(heard)
    }

    /** Whether [end] is open and hears its group. */
    public fun hears(end: PeerKey): Boolean = end in groups

    /** Asks the group behind [end] for the address of [name]; [result] hears it, or [MdnsResolution.Unresolved] after [budget]. */
    public fun query(
        name: String,
        end: PeerKey,
        budget: Duration,
        now: Nanos,
        result: MdnsQueryResult,
    ) {
        val group = groups[end]
        if (group == null) {
            result.answered(MdnsResolution.Unresolved(MdnsUnresolvedReason.GroupUnavailable))
            return
        }
        val type = if (end.toTransportAddress().ip is IpAddress.V4) MdnsMessage.TYPE_A else MdnsMessage.TYPE_AAAA
        queries += Query(name.lowercase(), type, end, now.after(budget), result)
        sends += Send(group.key, end, MdnsMessage.encodeQuery(name, type, factory), group.interfaces)
    }

    /** Stops answering for [name] and tells the group behind [end] so (RFC 6762 section 10.1). */
    public fun withdraw(
        name: MdnsHostName,
        end: PeerKey,
    ) {
        when (val goodbye = responder.withdraw(name)) {
            MdnsWithdrawal.NotAdvertised -> Unit
            is MdnsWithdrawal.Goodbye -> {
                val group = groups[end]
                if (group == null) goodbye.payload.freeIfNeeded() else sends += Send(group.key, end, goodbye.payload, group.interfaces)
            }
        }
    }

    /** An infinite [wait] ends at the end of time, and not before it begins. */
    private fun Nanos.after(wait: Duration): Nanos = Nanos(raw + minOf(wait.inWholeNanoseconds, Long.MAX_VALUE - raw))

    /** Whether everything written has been handed to the ends. */
    public val isQuiet: Boolean get() = sends.isEmpty()

    /** Gives back what was never sent and answers what was still asked. Call once, after the host stopped calling. */
    public fun release() {
        while (sends.isNotEmpty()) sends.removeFirst().message.freeIfNeeded()
        answer(queries.toList(), MdnsResolution.Unresolved(MdnsUnresolvedReason.ResolverClosed))
        tell(watches.toList(), heard = false)
    }

    private fun answer(
        these: List<Query>,
        resolution: MdnsResolution,
    ) {
        queries.removeAll(these)
        for (q in these) q.result.answered(resolution)
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val on = d.on
        val payload = d.payload
        val group = groups[on] ?: return
        if (!group.heardOthers && !group.reach.isThisHost(from.toTransportAddress().ip)) {
            groups[on] = Group(group.key, group.reach, group.interfaces, heardOthers = true)
            tell(watches.filter { it.on == on }, heard = true)
        }
        val start = payload.position()
        val response = responder.respond(payload, from.toTransportAddress())
        onResponse(response)
        when (response) {
            is MdnsResponse.Answer -> {
                sends +=
                    when (response.destination) {
                        // The sender's key as it came: a link-local address means nothing without its interface.
                        is MdnsDestination.Unicast -> Send(from, on, response.payload, ANY_WAY)
                        MdnsDestination.Multicast -> Send(group.key, on, response.payload, group.ways(d.via))
                    }
            }
            is MdnsResponse.Silent ->
                if (response.reason == MdnsSilenceReason.NotAQuery && queries.isNotEmpty()) {
                    payload.position(start)
                    for (record in MdnsMessage.decodeAnswers(payload)) {
                        val name = record.name.lowercase()
                        val type = MdnsMessage.typeOf(record.address)
                        answer(queries.filter { it.name == name && it.type == type }, MdnsResolution.Resolved(record.address))
                    }
                }
        }
    }

    /** An answer goes out where the question came in, and everywhere when the link did not say where that was. */
    private fun Group.ways(asked: Via): List<Via> = if (asked == Via.Unknown) interfaces else listOf(asked)

    /** Hands [s] over once for each of its ways; what finds no room goes on from there by the next flush. */
    private fun offer(
        s: Send,
        out: DatagramOutlet,
    ): Put {
        val at = s.message.position()
        while (s.gone < s.ways.size) {
            val put = out.put(s.to, s.from, s.message, SendOptions.Plain.via(s.ways[s.gone]))
            s.message.position(at)
            if (put == Put.Full) return put
            s.gone++
        }
        return Put.Taken
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ): Unit = Unit // a query that went nowhere runs out of time like one nobody answered

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        groups.remove(on)
        answer(queries.filter { it.on == on }, MdnsResolution.Unresolved(MdnsUnresolvedReason.GroupUnavailable))
        tell(watches.filter { it.on == on }, heard = false)
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        repeat(sends.size) {
            val s = sends.removeFirst()
            if (offer(s, out) == Put.Full) sends.addLast(s) else s.message.freeIfNeeded()
        }
        answer(queries.filter { it.until.raw <= now.raw }, MdnsResolution.Unresolved(MdnsUnresolvedReason.NoAnswer))
        tell(watches.filter { it.until.raw <= now.raw }, heard = false)
        var wake = DatagramWake.Idle
        for (q in queries) wake = wake.earlier(DatagramWake.at(q.until))
        for (w in watches) wake = wake.earlier(DatagramWake.at(w.until))
        return wake
    }

    private companion object {
        /** One datagram, by the interface the system chooses. */
        val ANY_WAY = listOf(Via.Unknown)
    }
}

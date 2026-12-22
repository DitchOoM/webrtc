package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.toPeerKey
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
    )

    private class Query(
        val name: String,
        val type: Int,
        val on: PeerKey,
        val until: Nanos,
        val result: MdnsQueryResult,
    )

    private val groups = HashMap<PeerKey, PeerKey>()
    private val sends = ArrayDeque<Send>()
    private val queries = ArrayList<Query>()

    /** [end] is hosted now and hears [group]. Between turns, as every function here. */
    public fun joined(
        end: PeerKey,
        group: PeerKey,
    ) {
        groups[end] = group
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
        queries += Query(name.lowercase(), type, end, Nanos(now.raw + budget.inWholeNanoseconds), result)
        sends += Send(group, end, MdnsMessage.encodeQuery(name, type, factory))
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
                if (group == null) goodbye.payload.freeIfNeeded() else sends += Send(group, end, goodbye.payload)
            }
        }
    }

    /** Whether everything written has been handed to the ends. */
    public val isQuiet: Boolean get() = sends.isEmpty()

    /** Gives back what was never sent and answers what was still asked. Call once, after the host stopped calling. */
    public fun release() {
        while (sends.isNotEmpty()) sends.removeFirst().message.freeIfNeeded()
        answer(queries.toList(), MdnsResolution.Unresolved(MdnsUnresolvedReason.ResolverClosed))
    }

    private fun answer(
        these: List<Query>,
        resolution: MdnsResolution,
    ) {
        queries.removeAll(these)
        for (q in these) q.result.answered(resolution)
    }

    override fun onDatagram(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
        now: Nanos,
    ) {
        val group = groups[on] ?: return
        val start = payload.position()
        val response = responder.respond(payload, from.toTransportAddress())
        onResponse(response)
        when (response) {
            is MdnsResponse.Answer -> {
                val to =
                    when (val d = response.destination) {
                        is MdnsDestination.Unicast -> d.to.toPeerKey()
                        MdnsDestination.Multicast -> group
                    }
                sends += Send(to, on, response.payload)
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

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ): Unit = Unit // a query that went nowhere runs out of time like one nobody answered

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) {
        groups.remove(on)
        answer(queries.filter { it.on == on }, MdnsResolution.Unresolved(MdnsUnresolvedReason.GroupUnavailable))
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        repeat(sends.size) {
            val s = sends.removeFirst()
            if (out.put(s.to, s.from, s.message) == Put.Full) sends.addLast(s) else s.message.freeIfNeeded()
        }
        answer(queries.filter { it.until.raw <= now.raw }, MdnsResolution.Unresolved(MdnsUnresolvedReason.NoAnswer))
        var wake = DatagramWake.Idle
        for (q in queries) wake = wake.earlier(DatagramWake.at(q.until))
        return wake
    }
}

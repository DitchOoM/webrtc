@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.webrtc.linktrial

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.EcnMark
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceEvent
import com.ditchoom.webrtc.ice.IceOutput
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Instant

private val EPOCH = Instant.fromEpochMilliseconds(0)
private fun Nanos.toInstant(): Instant = EPOCH + Duration.parse("${raw}ns")
private fun Instant.toNanos(): Nanos = Nanos((this - EPOCH).inWholeNanoseconds)

/**
 * ONE unchanged [IceAgent] over SEVERAL links (one per host candidate). A [DatagramMachine] sees one link; ICE is a
 * machine over a SET of sockets, so this host has to exist: it fans the agent's `Transmit(fromBase, to)` out to the
 * per-link machines and fans every received datagram in with its `localBase`. Nothing in socket's shape names a
 * socket set (the inventory predicted it: machine input and output need a socket id).
 */
class IceHost(role: IceRole, seed: Int, config: IceConfig = IceConfig()) {
    val agent = IceAgent(role, Random(seed), config)
    private val outbound = HashMap<PeerKey, ArrayDeque<Pair<PeerKey, ReadBuffer>>>()
    val states = ArrayList<IceConnectionState>()
    var path: IcePath = IcePath.Unnominated
        private set
    val state: IceConnectionState get() = agent.state
    var receivedOnLocal = ArrayList<Pair<PeerKey, PeerKey>>() // (arrivedOn, from) per received datagram, for the tests

    fun socket(base: PeerKey): DatagramMachine = IceSocket(this, base)

    fun post(event: IceEvent, now: Nanos) = apply(agent.handle(event, now.toInstant()))

    private fun apply(outs: List<IceOutput>) {
        for (o in outs) when (o) {
            is IceOutput.Transmit -> outbound.getOrPut(o.fromBase.toPeerKey()) { ArrayDeque() }.addLast(o.to.toPeerKey() to o.data)
            is IceOutput.ConnectionStateChanged -> states += o.state
            is IceOutput.PathChanged -> path = o.path
            is IceOutput.RemoteCandidateDiscarded -> {}
        }
    }

    internal fun tick(now: Nanos) {
        val due = agent.nextDeadline(now.toInstant())
        if (due != null && due.toNanos().raw <= now.raw) apply(agent.handle(IceEvent.TimerFired, now.toInstant()))
    }

    internal fun received(from: PeerKey, on: PeerKey, payload: ReadBuffer, now: Nanos) {
        receivedOnLocal += on to from
        apply(agent.handle(IceEvent.DatagramReceived(on.toTransportAddress(), from.toTransportAddress(), payload), now.toInstant()))
    }

    internal fun drain(base: PeerKey, out: DatagramOutlet) {
        val q = outbound[base] ?: return
        while (q.isNotEmpty()) {
            val (to, data) = q.first()
            if (!out.put(to, base, data)) return
            q.removeFirst()
            data.freeIfNeeded() // "send it, then release it" (IceOutput.Transmit): put copied it into the record block
        }
    }

    internal fun wake(): Next = agent.nextDeadline(EPOCH)?.let { Next.wakeAt(it.toNanos()) } ?: Next.Idle
    internal fun nextAt(now: Nanos): Next = agent.nextDeadline(now.toInstant())?.let { Next.wakeAt(it.toNanos()) } ?: Next.Idle
}

private class IceSocket(private val host: IceHost, private val base: PeerKey) : DatagramMachine {
    override fun onDatagram(from: PeerKey, on: PeerKey, payload: ReadBuffer, mark: EcnMark, now: Nanos) = host.received(from, on, payload, now)

    override fun onPeerRefused(peer: PeerKey, refusal: DatagramRefusal, now: Nanos) {
        // WANTED: tell the agent "this pair's remote refused" (RFC 8445 §7.2.5.2.1: ICMP error => pair Failed, early).
        // IceEvent has no such input today, so the refusal is dropped and the pair waits out Rc/Rm. See write-up.
    }

    override fun onFlush(out: DatagramOutlet, now: Nanos): Next {
        host.tick(now)
        host.drain(base, out)
        return host.nextAt(now)
    }
}

@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.TransportAddress
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Two agents without sockets or coroutines, and a wire between them that delivers what [arrives] lets through. */
internal class TwoAgents(
    private val latency: Duration,
    config: IceConfig = IceConfig(),
    /** Who begins as the controlling one. */
    aliceIs: IceRole = IceRole.Controlling,
    bobIs: IceRole = aliceIs.opposite,
    private val arrives: (from: TransportAddress, to: TransportAddress) -> Boolean,
) {
    val alice = IceAgent(aliceIs, Random(1), config)
    val bob = IceAgent(bobIs, Random(2), config)

    /** What each message that arrives arrives after, besides [latency]: one more copy for each. */
    var copies: (number: Int) -> List<Duration> = { listOf(Duration.ZERO) }
    private var sent = 0

    /** Takes the checks that nominate off the wire. */
    var losesNominations = false

    /** Sees every message that is sent, where from, and a copy of its bytes. */
    var watches: (TransportAddress, StunMessage, ReadBuffer) -> Unit = { _, _, _ -> }

    private class Underway(
        val at: Instant,
        val to: IceAgent,
        val fromBase: TransportAddress,
        val destination: TransportAddress,
        val data: ReadBuffer,
    )

    private val start = Instant.fromEpochSeconds(0)
    private var now = start
    private val wire = ArrayDeque<Underway>()
    val elapsed: Duration get() = now - start

    fun signal(
        ofAlice: List<IceCandidate>,
        ofBob: List<IceCandidate>,
    ) {
        handle(alice, IceEvent.SetRemoteCredentials(bob.localCredentials))
        handle(bob, IceEvent.SetRemoteCredentials(alice.localCredentials))
        for (candidate in ofAlice) handle(alice, IceEvent.AddLocalCandidate(candidate))
        for (candidate in ofBob) handle(bob, IceEvent.AddLocalCandidate(candidate))
        for (candidate in ofAlice) handle(bob, IceEvent.AddRemoteCandidate(candidate))
        for (candidate in ofBob) handle(alice, IceEvent.AddRemoteCandidate(candidate))
    }

    /** Runs until [done] or for [limit]; whether it was done. */
    fun run(
        limit: Duration,
        done: () -> Boolean,
    ): Boolean {
        val end = now + limit
        while (!done()) {
            val next = listOfNotNull(alice.nextDeadline(now), bob.nextDeadline(now), wire.firstOrNull()?.at).minOrNull()
            if (next == null || next > end) {
                now = end
                return done()
            }
            now = maxOf(now, next)
            while (wire.firstOrNull()?.let { it.at <= now } == true) {
                val arrived = wire.removeFirst()
                handle(arrived.to, IceEvent.DatagramReceived(arrived.destination, arrived.fromBase, arrived.data))
            }
            for (agent in listOf(alice, bob)) if (agent.nextDeadline(now)?.let { it <= now } == true) handle(agent, IceEvent.TimerFired)
        }
        return true
    }

    fun handle(
        agent: IceAgent,
        event: IceEvent,
    ) {
        for (output in agent.handle(event, now)) {
            if (output !is IceOutput.Transmit) continue
            // A copy: the agent may take its buffer back before the datagram arrives.
            val copy = BufferFactory.managed().allocate(output.data.remaining().bytes)
            copy.write(output.data.slice())
            copy.resetForRead()
            val message = (StunMessage.decode(copy.slice()) as StunDecodeResult.Success).message
            watches(output.fromBase, message, copy.slice())
            val nominates = message.attributes.any { it.type == IceAttributes.USE_CANDIDATE }
            if (!arrives(output.fromBase, output.to) || (losesNominations && nominates)) continue
            for (more in copies(sent++)) {
                val at = now + latency + more
                val place = wire.indexOfFirst { it.at > at }.let { if (it < 0) wire.size else it }
                wire.add(place, Underway(at, if (agent === alice) bob else alice, output.fromBase, output.to, copy.slice()))
            }
        }
    }

    fun close() {
        alice.close()
        bob.close()
    }
}

internal val IceAgent.isConnected: Boolean get() = state is IceConnectionState.Connected || state is IceConnectionState.Completed

internal val IceAgent.selectedPair: CandidatePair? get() = (path as? IcePath.Nominated)?.pair

internal fun literal(
    ip: String,
    port: Int,
): TransportAddress = checkNotNull(transportAddressOrNull(ip, port)) { "$ip $port" }

internal fun utf8Buffer(text: String): ReadBuffer {
    val bytes = text.encodeToByteArray()
    val buffer = BufferFactory.managed().allocate(bytes.size.bytes)
    for (byte in bytes) buffer.writeByte(byte)
    buffer.resetForRead()
    return buffer
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.webrtc.sctp.datachannel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.datagramsim.Fate
import com.ditchoom.datagramsim.ImpairedLink
import com.ditchoom.datagramsim.Impairment
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.sctp.TransportErrorDetection
import com.ditchoom.webrtc.sctp.association.PathAddressFamily
import com.ditchoom.webrtc.sctp.association.PathOverheadBytes
import com.ditchoom.webrtc.sctp.association.SctpConfig
import com.ditchoom.webrtc.sctp.association.SctpPathShape
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlin.random.Random
import kotlin.time.Duration

/**
 * Two [DataChannelMachine]s on socket's virtual datagram network, one host each, driven from a coroutine on the test scheduler's
 * clock: the network's time is the test's virtual time, so a `delay` in a test moves both. Loss and delay are the network's, drawn
 * from [seed]. Nothing sleeps: the pump waits one virtual millisecond between turns.
 */
internal class MachinePair(
    private val scope: CoroutineScope,
    private val lossRate: Double = 0.0,
    private val delay: Duration = Duration.ZERO,
    seed: Long = 42L,
) {
    private val factory = BufferFactory.Default
    private val net = VirtualDatagramNet(factory, latencyNanos = 0L)
    private val random = Random(seed)
    private val scheduler: TestCoroutineScheduler? = scope.coroutineContext[TestCoroutineScheduler]
    private val clientEnd = PeerKey.v4(5000, 0x0A000001L)
    private val serverEnd = PeerKey.v4(5001, 0x0A000002L)
    private val hosts = ArrayList<DatagramHost>()
    private val links = ArrayList<ImpairedLink>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var pumping = false

    private fun impairment() =
        Impairment { _, from, _, _ ->
            when {
                from == clientEnd && blackholeClientToServer -> Fate.Lost
                from == serverEnd && blackholeServerToClient -> Fate.Lost
                lossRate > 0.0 && random.nextDouble() < lossRate -> Fate.Lost
                else -> Fate.After(delay.inWholeNanoseconds)
            }
        }

    fun client(
        config: SctpConfig = SctpConfig(),
        random: Random = Random(1),
    ): DataChannelMachine = machine(clientEnd, serverEnd, SctpRole.Client, config, random)

    fun server(
        config: SctpConfig = SctpConfig(),
        random: Random = Random(2),
    ): DataChannelMachine = machine(serverEnd, clientEnd, SctpRole.Server, config, random)

    private fun machine(
        local: PeerKey,
        peer: PeerKey,
        role: SctpRole,
        config: SctpConfig,
        random: Random,
    ): DataChannelMachine =
        host(
            DataChannelMachine(
                local,
                peer,
                { shape },
                role,
                config,
                random,
                TransportErrorDetection.CrcOnly,
                { null },
                QueuedArrivals(),
            ) { signal.trySend(Unit) },
            local,
        )

    private fun <M : DatagramMachine> host(
        machine: M,
        local: PeerKey,
    ): M {
        val host = DatagramHost(machine, factory)
        val link = ImpairedLink(net, net.link(local), factory, impairment())
        host.add(local, link)
        if (local == clientEnd) {
            link.tap = clientTap
            link.paused = holdClientToServer
        }
        hosts += host
        links += link
        hostOf[local] = host
        if (!pumping) {
            pumping = true
            scope.launch { pump() }
        }
        signal.trySend(Unit)
        return machine
    }

    private val shape = SctpPathShape(PathAddressFamily.Ipv4, PathOverheadBytes(28))
    private val hostOf = HashMap<PeerKey, DatagramHost>()

    /** The network's time is the test scheduler's, in nanoseconds. */
    private fun clockNanos(): Long = (scheduler?.currentTime ?: 0L) * MS

    /**
     * Runs the hosts whenever something happened: a command was posted, a datagram is due or a machine's timer is. Between
     * those the pump waits on the test scheduler, so a test that advances its virtual time moves the network with it.
     */
    private suspend fun pump() {
        while (true) {
            val until = clockNanos()
            net.run(hosts, limit = Nanos(until), impaired = links) { false }
            if (net.now.raw < until) net.advanceTo(Nanos(until))
            var wake = net.nextDelivery()
            for (host in hosts.toList()) wake = wake.earlier(host.turn(net.now))
            for (link in links) wake = wake.earlier(link.nextRelease())
            val at = wake.fold({ null }, { time -> time.raw })
            if (at == null) {
                signal.receive()
            } else {
                val waitMs = ((at - until) + MS - 1) / MS
                if (waitMs <= 0) continue
                select<Unit> {
                    signal.onReceive { }
                    onTimeout(waitMs) { }
                }
            }
        }
    }

    /** While true the client's datagrams are held back, in order; clearing it sends them. */
    var holdClientToServer: Boolean = false
        set(value) {
            field = value
            links.firstOrNull { it.inner.local == clientEnd }?.paused = value
            signal.trySend(Unit)
        }

    /** While true every datagram the client sends is lost: a mute peer, not a gone one. */
    var blackholeClientToServer: Boolean = false

    /** While true every datagram the server sends is lost. */
    var blackholeServerToClient: Boolean = false

    /** Sees a copy of every datagram the client sends. */
    fun tapClient(tap: (ByteArray) -> Unit) {
        clientTap = tap
        links.firstOrNull()?.tap = tap
    }

    private var clientTap: ((ByteArray) -> Unit)? = null

    /** The client's socket goes away under it: its machine is told the link is lost. */
    fun closeClientEnd() {
        hostOf[clientEnd]?.remove(clientEnd, Nanos(clockNanos()))
        signal.trySend(Unit)
    }

    /** Both sockets go away: each machine is told its link is lost, as when the connection is torn down underneath them. */
    fun cutWire() {
        closeClientEnd()
        closeServerEnd()
    }

    /** The server's socket goes away under it, as when the process closes it: its machine is told the link is lost. */
    fun closeServerEnd() {
        hostOf[serverEnd]?.remove(serverEnd, Nanos(clockNanos()))
        signal.trySend(Unit)
    }

    /** A datagram of [size] bytes arrives from the server's address although no machine answers for it, as a straggler would. */
    fun straggler(size: Int) {
        val machine =
            object : DatagramMachine {
                var sent = false

                override fun onDatagram(
                    from: PeerKey,
                    on: PeerKey,
                    payload: ReadBuffer,
                    mark: Ecn,
                    now: Nanos,
                ) = Unit

                override fun onPeerRefused(
                    peer: PeerKey,
                    on: PeerKey,
                    why: DatagramRefusal,
                    now: Nanos,
                ) = Unit

                override fun onLinkLost(
                    on: PeerKey,
                    why: DatagramRefusal,
                    now: Nanos,
                ) = Unit

                override fun onFlush(
                    out: DatagramOutlet,
                    now: Nanos,
                ): DatagramWake {
                    if (!sent) {
                        val room = out.buffer(serverEnd)
                        repeat(size) { room.writeByte(0x55) }
                        if (out.cut(clientEnd) == Put.Taken) sent = true
                    }
                    return DatagramWake.Idle
                }
            }
        host(machine, serverEnd)
    }
}

/** Keeps the channels the peer opens until a test takes them. */
internal class QueuedArrivals : ChannelArrivals {
    val channels = Channel<DataChannelConnection>(Channel.UNLIMITED)

    override fun onChannel(channel: DataChannelConnection) {
        channels.trySend(channel)
    }

    override fun onNoMoreChannels() {
        channels.close()
    }
}

/** The next channel the peer opens, of a machine made with [QueuedArrivals]. */
internal suspend fun DataChannelMachine.accept(): DataChannelConnection = (arrivals as QueuedArrivals).channels.receive()

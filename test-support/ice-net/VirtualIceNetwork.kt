package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.driveDatagrams
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.nanoseconds

/**
 * An [IceNetwork] over one [VirtualDatagramNet], on the clock of a coroutine test: [clockNanos] reads the test scheduler, and a loop
 * waits by suspending on it, so a session's whole life runs in virtual time.
 */
class VirtualIceNetwork(
    factory: BufferFactory,
    latencyNanos: Long = 0,
    private val clockNanos: () -> Long,
) : IceNetwork {
    val net = VirtualDatagramNet(factory, latencyNanos)
    private val loops = ArrayList<Loop>()
    private val open = HashMap<TransportAddress, DatagramLink>()
    private var nextPort = 40_000
    private var announced = 0

    /** Decides which addresses cannot be opened. */
    var refuses: (TransportAddress) -> Boolean = { false }

    /** The ends open now. */
    val openEnds: Set<TransportAddress> get() = open.keys.toSet()

    /** Every end ever opened, in order. */
    val everOpened = ArrayList<TransportAddress>()

    /** Hosts [machine] on [ends], as a server beside the sessions. */
    fun serve(
        scope: CoroutineScope,
        machine: DatagramMachine,
        factory: BufferFactory,
        vararg ends: TransportAddress,
    ): DatagramLoop {
        val loop = enter()
        val driven = driveDatagrams(scope, loop, machine, factory)
        for (end in ends) {
            val opened = loop.open(end) as EndOpened.Opened
            driven.post(LoopCommand { host, _ -> host.add(end.toPeerKey(), opened.link) })
        }
        return driven
    }

    /** The interface under [end] goes away: its socket reports it is closed. */
    fun takeDown(end: TransportAddress) {
        open.getValue(end).close()
        for (loop in loops) loop.wake()
    }

    override fun enter(): LoopNetwork = Loop().also { loops += it }

    private inner class Loop : LoopNetwork {
        private val news = Channel<Unit>(Channel.CONFLATED)

        override fun now(): Nanos {
            val now = Nanos(clockNanos())
            if (now.raw > net.now.raw) net.advanceTo(now)
            return now
        }

        override fun open(at: TransportAddress): EndOpened {
            now()
            if (refuses(at)) return EndOpened.Refused(DatagramRefusal.Address.Unavailable)
            val local = if (at.port.toInt() == 0) TransportAddress(at.ip, (nextPort++).toUShort()) else at
            if (local in open) return EndOpened.Refused(DatagramRefusal.Address.InUse)
            val inner = net.link(local.toPeerKey())
            val link = OpenLink(local, inner)
            open[local] = link
            everOpened += local
            return EndOpened.Opened(local, link)
        }

        override suspend fun park(until: DatagramWake) {
            // What this loop sent is news for the others, who are woken to look when it arrives.
            if (net.takenCount != announced) {
                announced = net.takenCount
                for (loop in loops) if (loop !== this) loop.wake()
            }
            val wait = until.earlier(net.nextDelivery()).fold({ Long.MAX_VALUE }, { it.raw - now().raw })
            when {
                wait <= 0 -> yield()
                wait == Long.MAX_VALUE -> news.receive()
                else -> waitFor(wait)
            }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun waitFor(nanos: Long) =
            select {
                news.onReceive {}
                onTimeout(nanos.nanoseconds) {}
            }

        override fun wake() {
            news.trySend(Unit)
        }

        override fun close() {
            loops -= this
        }
    }

    private inner class OpenLink(
        private val local: TransportAddress,
        private val inner: DatagramLink,
    ) : DatagramLink by inner {
        override fun close(): LinkClosed {
            open.remove(local)
            return inner.close()
        }
    }
}

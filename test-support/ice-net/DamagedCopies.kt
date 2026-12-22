@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.IceNetwork
import com.ditchoom.webrtc.ice.LoopNetwork
import com.ditchoom.webrtc.ice.ParkedLoop
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.yield
import kotlin.random.Random

/** An [IceNetwork] where each datagram arrives after [copies] of itself, each with one bit of [damaging] another. */
internal class DamagedCopies(
    private val under: IceNetwork,
    private val random: Random,
    private val copies: Int,
    private val damages: (ByteArray) -> Boolean = { true },
) : IceNetwork {
    /** How many damaged ones were handed in. */
    var handedIn = 0
        private set

    override fun enter(): LoopNetwork = under.enter().wrapping { Loop(it) }

    private class Waiting(
        val bytes: ByteArray,
        val family: PeerFamily,
        val port: Int,
        val hi: Long,
        val lo: Long,
        val scope: Int,
    )

    private inner class Loop(
        private val inner: ParkedLoop,
    ) : ParkedLoop by inner {
        private val ends = ArrayList<End>()

        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened =
            when (val opened = inner.open(at, fragmentation)) {
                is EndOpened.Opened -> EndOpened.Opened(opened.local, End(opened.link).also { ends += it })
                is EndOpened.Refused -> opened
            }

        override suspend fun park(until: DatagramWake) = if (ends.any { it.waiting.isNotEmpty() }) yield() else inner.park(until)
    }

    private inner class End(
        private val link: DatagramLink,
    ) : DatagramLink by link {
        val waiting = ArrayDeque<Waiting>()

        override fun close() = link.close().also { waiting.clear() }

        override fun receive(into: ReceiveRecords): ReceiveResult {
            if (waiting.isEmpty()) {
                val caught = Caught(into)
                when (val got = link.receive(caught)) {
                    is ReceiveResult.Got -> for (real in caught.all) {
                        if (damages(real.bytes)) {
                            repeat(copies) {
                                handedIn++
                                val bit = random.nextInt(real.bytes.size * 8)
                                val bytes = real.bytes.copyOf().also { it[bit / 8] = (it[bit / 8].toInt() xor (1 shl bit % 8)).toByte() }
                                waiting += Waiting(bytes, real.family, real.port, real.hi, real.lo, real.scope)
                            }
                        }
                        waiting += real
                    }
                    else -> return got
                }
            }
            var n = 0
            while (n < into.capacity && waiting.isNotEmpty()) {
                val next = waiting.removeFirst()
                val offset = n * into.slotBytes
                for (i in next.bytes.indices) into.memory[offset + i] = next.bytes[i]
                into.fill(n, offset, next.bytes.size)
                into.from(n, next.family, next.port, next.hi, next.lo, next.scope)
                n++
            }
            return ReceiveResult.Got(n)
        }
    }

    private class Caught(
        private val into: ReceiveRecords,
    ) : ReceiveRecords by into {
        val all = ArrayList<Waiting>()
        private var bytes = ByteArray(0)

        override fun fill(
            index: Int,
            offset: Int,
            length: Int,
        ) {
            bytes = ByteArray(length) { into.memory[offset + it] }
        }

        override fun from(
            index: Int,
            family: PeerFamily,
            port: Int,
            hi: Long,
            lo: Long,
            scope: Int,
        ) {
            all += Waiting(bytes, family, port, hi, lo, scope)
        }
    }
}

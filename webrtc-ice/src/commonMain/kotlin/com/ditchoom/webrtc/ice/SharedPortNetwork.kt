@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.IpAddress
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.DatagramDrop
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.PeerAddress
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceivedDatagram
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.endpoint
import com.ditchoom.webrtc.stun.EntropyRandom
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.CoroutineContext

/**
 * Any number of sessions on one UDP port, which may be shared with other protocols ([SharedPortChannel]). The sessions run where [base] runs them,
 * and what they need beside the port (an end toward a TURN server, the group of mDNS) is a socket of [base]'s.
 *
 * ## Whose datagram it is
 * One reader takes every datagram, and copies it for the session it belongs to:
 * - a check goes to the session that knows the user it names ([PortRoutes.begins]);
 * - an answer goes to the session that sent the question, by its transaction id;
 * - everything else goes by where it comes from, to the session whose peer has shown to be there ([PortRoutes.shown]);
 * - a question that names nobody (RFC 8489 section 12, "Basic Server Behavior") is answered by the reader itself.
 *
 * Whatever is none of these is dropped, and nothing of it is kept. The reader verifies no key: who may use an address is what a session says after
 * its agent has verified a message, so a datagram alone never changes where anything goes. An address one session has is given to another only when
 * an answer came from there ([ShownBy.Answer]): the source of a check can be made up by whoever has credentials of his own.
 *
 * ## What is bounded
 * The sessions ([MOST_SESSIONS]), for each its names, addresses and questions, and the memory for datagrams that wait: [SLOTS] for all together, for one
 * [MOST_WAITING] of them and never more than its share of what is left ([SHARE_OF_WHAT_IS_LEFT]).
 * A session's entries go with it. The reader makes nothing for a datagram.
 *
 * @param reader where the port is read. It is not the application's thread, and it may not be one that waits for a session to end.
 */
@InternalIceApi
public class SharedPortNetwork(
    private val base: IceNetwork,
    private val channel: SharedPortChannel,
    private val factory: BufferFactory,
    reader: CoroutineContext,
) : IceNetwork {
    private val local = channel.local
    private val anyV4 = (local.ip as? IpAddress.V4)?.bits == 0
    private val anyV6 = (local.ip as? IpAddress.V6)?.let { it.hi == 0L && it.lo == 0L } == true

    private val slots = PortSlots(factory, SLOTS, SLOT_BYTES)

    /** Whoever may touch the slots: this network until it is closed, its reader, and every open end. The last one frees them. */
    private val holds = AtomicInt(2)
    private val gate = PortSender(channel, slots)
    private val nobody = PortSession(PeerFamily.Unknown)
    private val routes = RouteTable(nobody, EntropyRandom())
    private val sessions = AtomicInt(0)
    private val state = AtomicInt(OPEN)
    private val closed = AtomicBoolean(false)

    private val nobodys = AtomicLong(0)
    private val late = AtomicLong(0)

    /** Datagrams that were nobody's. */
    public val strangers: Long get() = nobodys.load()

    /** Datagrams there was no room for. */
    public val overflowed: Long get() = late.load()

    /** What leads to the sessions: their names, the addresses of their peers and their questions. */
    public val routeCount: Int get() = routes.count { true }

    /** The generations that answer. */
    public val nameCount: Int get() = routes.count { (it ushr KIND_SHIFT) == KEY_UFRAG }

    /** The room for datagrams that wait: how much there is, and how much of it is free. */
    public val slotCount: Int get() = slots.count
    public val spareSlotCount: Int get() = slots.spareCount

    private val reading = PortReader()

    init {
        CoroutineScope(reader + Job()).launch(start = CoroutineStart.ATOMIC) {
            try {
                channel.receiveEach(reading::route)
            } finally {
                state.store(OVER)
                routes.forEach { it.wake() } // their links say that they are lost
                reading.release()
                leave()
            }
        }
    }

    override val setup: CoroutineContext get() = base.setup

    override fun networkChanged(): Unit = base.networkChanged()

    override fun close() {
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        base.close()
        channel.detach()
        leave()
    }

    override fun enter(): LoopNetwork =
        when (val loop = base.enter()) {
            is ParkedLoop -> Parked(loop, PortSession(PeerFamily.V4))
            is HostingLoop -> Hosting(loop, PortSession(PeerFamily.V4))
        }

    private fun enterMemory(): Boolean {
        while (true) {
            val now = holds.load()
            if (now == 0) return false
            if (holds.compareAndSet(now, now + 1)) return true
        }
    }

    private fun leave() {
        if (holds.decrementAndFetch() == 0) slots.free()
    }

    private inner class Parked(
        private val loop: ParkedLoop,
        private val session: PortSession,
    ) : ParkedLoop by loop {
        override val routes: PortRoutes get() = session

        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened = if (isHere(at)) session.open(at, fragmentation, loop::wake) else loop.open(at, fragmentation)

        override fun close() {
            session.close()
            loop.close()
        }
    }

    private inner class Hosting(
        private val loop: HostingLoop,
        private val session: PortSession,
    ) : HostingLoop by loop {
        override val routes: PortRoutes get() = session

        /** A machine opens its ends after this. */
        private val wake = AtomicReference<() -> Unit> {}

        override fun host(
            machine: DatagramMachine,
            ended: (HostedEnd) -> Unit,
        ): HostedMachine = loop.host(machine, ended).also { wake.store(it::wake) }

        override fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
        ): EndOpened = if (isHere(at)) session.open(at, fragmentation, wake.load()) else loop.open(at, fragmentation)

        override fun close() {
            session.close()
            loop.close()
        }
    }

    /** Whether [at] is on the shared port. */
    private fun isHere(at: TransportAddress): Boolean {
        if (at.port.toInt() != local.port.number) return false
        val key = at.toPeerKey()
        return anyV6 || (anyV4 && key.family == PeerFamily.V4) || key.isAt(local.ip)
    }

    /** One session: its ends, and what leads to it. Its loop changes it, and the reader only looks. */
    internal inner class PortSession(
        /** [PeerFamily.Unknown] for the one that stands for nobody. */
        private val family: PeerFamily,
    ) : PortRoutes {
        private val ends = AtomicReference<List<PortEnd>>(emptyList())
        private val waiting = AtomicInt(0)
        private var counted = false

        /** What is kept for this one, to take it out of the table again: a session is on one thread at a time. */
        private val names = ArrayList<Ufrag>(2)
        private val addresses = ArrayList<PeerKey>(2)

        /** Those of [addresses] an answer has come from. */
        private val answered = HashSet<PeerKey>(2)

        /** The one of [addresses] the last data came from. */
        private var carrying = PeerKey.Unknown
        private val asked = LongArray(2 * MOST_ASKED)
        private var askedCount = 0

        fun open(
            at: TransportAddress,
            fragmentation: EndFragmentation,
            onNews: () -> Unit,
        ): EndOpened {
            val key = at.toPeerKey()
            if (ends.load().any { it.local == key }) return EndOpened.Refused(DatagramRefusal.Address.InUse)
            if (state.load() == OVER) return EndOpened.Refused(DatagramRefusal.LinkRefusal.Closed)
            if (!counted) {
                if (sessions.incrementAndFetch() > MOST_SESSIONS) {
                    sessions.decrementAndFetch()
                    return EndOpened.Refused(DatagramRefusal.LinkRefusal.Broken.OutOfMemory)
                }
                counted = true
            }
            if (!enterMemory()) return EndOpened.Refused(DatagramRefusal.LinkRefusal.Closed)
            val end = PortEnd(this@SharedPortNetwork, this, key, way(key, fragmentation), onNews)
            ends.store(ends.load() + end)
            return EndOpened.Opened(at, end)
        }

        private fun way(
            at: PeerKey,
            fragmentation: EndFragmentation,
        ): SendWay = channel.way(if (anyV4 || anyV6) (at.endpoint() as PeerAddress.Endpoint).address.ip else local.ip, fragmentation)

        fun closed(end: PortEnd) {
            ends.store(ends.load() - end)
            leave()
        }

        fun close() {
            for (name in names) StunPeek.ufragWords(name.value) { a, b, c -> routes.remove(a, b, c, this) }
            names.clear()
            for (at in addresses) routes.remove(at.hi, at.lo, addressKind(at.family, at.port), this)
            addresses.clear()
            answered.clear()
            for (i in 0 until minOf(askedCount, MOST_ASKED)) routes.remove(asked[2 * i], asked[2 * i + 1], TRANSACTION, this)
            askedCount = 0
            if (counted) sessions.decrementAndFetch()
            counted = false
        }

        fun wake() = ends.load().forEach { it.onNews() }

        override fun begins(ufrag: Ufrag) {
            if (ufrag in names) return
            names += ufrag
            StunPeek.ufragWords(ufrag.value) { a, b, c -> routes.setIfFree(a, b, c, this) }
        }

        override fun ends(ufrag: Ufrag) {
            if (names.remove(ufrag)) StunPeek.ufragWords(ufrag.value) { a, b, c -> routes.remove(a, b, c, this) }
        }

        override fun shown(
            peer: TransportAddress,
            by: ShownBy,
        ) {
            val key = peer.toPeerKey()
            val kind = addressKind(key.family, key.port)
            when (by) {
                ShownBy.Check -> if (!routes.setIfFree(key.hi, key.lo, kind, this)) return
                ShownBy.Answer -> {
                    if (routes.find(key.hi, key.lo, kind) !== this) routes.set(key.hi, key.lo, kind, this)
                    answered += key
                }
            }
            // The one that has shown itself last stays longest. The one in use does it every few seconds only, while a peer with many tries them all.
            addresses -= key
            addresses += key
            if (addresses.size > MOST_ADDRESSES) forgetOne()
        }

        /** The oldest goes that nobody has answered from, and where all have, the oldest: never the one just shown, nor the one in use. */
        private fun forgetOne() {
            var gone = if (addresses[0] == carrying) 1 else 0
            for (i in 0 until addresses.lastIndex) {
                if (addresses[i] in answered || addresses[i] == carrying) continue
                gone = i
                break
            }
            val oldest = addresses.removeAt(gone)
            answered -= oldest
            routes.remove(oldest.hi, oldest.lo, addressKind(oldest.family, oldest.port), this)
        }

        /** Data has come from [peer], so that is the address in use. */
        fun carries(peer: PeerBits) {
            if (peer.isAt(carrying)) return
            for (i in addresses.indices) if (peer.isAt(addresses[i])) carrying = addresses[i]
        }

        /** A question of this session goes out: its answer is this session's. */
        fun asks(
            idA: Long,
            idB: Long,
        ) {
            if (routes.find(idA, idB, TRANSACTION) === this) return // it is sent again
            val at = 2 * (askedCount++ % MOST_ASKED)
            if (askedCount > MOST_ASKED) routes.remove(asked[at], asked[at + 1], TRANSACTION, this)
            asked[at] = idA
            asked[at + 1] = idB
            routes.set(idA, idB, TRANSACTION, this)
        }

        /** [datagram] is for this session. [on] is the address it was sent to, where the port tells. */
        fun deliver(
            datagram: ReadBuffer,
            peer: SocketAddress,
            on: SocketAddress,
        ) {
            val end = endAt(on, peer)
            if (end === null || waiting.load() >= minOf(MOST_WAITING, slots.left / SHARE_OF_WHAT_IS_LEFT)) return drop()
            val slot = slots.take()
            if (slot === slots.NONE_FREE) return drop()
            slot.fill(datagram)
            slot.peer.set(peer)
            waiting.incrementAndFetch()
            if (!end.offer(slot)) {
                taken()
                slots.giveBack(slot)
                drop()
            }
        }

        fun taken() {
            waiting.decrementAndFetch()
        }

        private fun drop() {
            late.incrementAndFetch()
        }

        private fun endAt(
            on: SocketAddress,
            peer: SocketAddress,
        ): PortEnd? {
            val open = ends.load()
            if (on !== PortSlots.NO_ADDRESS) for (i in open.indices) if (open[i].local.isAt(on.ip)) return open[i]
            // The port does not tell where it came to: the first end of the peer's family stands for all.
            val v4 = v4Of(peer.ip) != NOT_V4
            for (i in open.indices) if ((open[i].local.family == PeerFamily.V4) == v4) return open[i]
            return null
        }

        val isNobody: Boolean get() = family == PeerFamily.Unknown
    }

    internal val isOver: Boolean get() = state.load() == OVER
    internal val room: PortSlots get() = slots
    internal val maxPayload get() = channel.maxPayload

    /** The one send there is for all threads. */
    internal fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        way: SendWay,
    ): RecordOutcome =
        when (val answer = gate.send(to, payload, way)) {
            DatagramSend.Sent -> RecordOutcome.Sent
            is DatagramSend.Dropped ->
                when (answer.reason) {
                    DatagramDrop.Full -> RecordOutcome.WouldBlock
                    DatagramDrop.TooBig -> TOO_LARGE
                    DatagramDrop.Unreachable, DatagramDrop.Closed -> NO_ROUTE
                }
            // What the system says beside the four drops is about this datagram and this peer.
            is DatagramSend.Failed -> NO_ROUTE
        }

    /** What reads the port. Everything in it is the reader's alone. */
    private inner class PortReader {
        private val peek = StunPeek()
        private val answer: PlatformBuffer = factory.allocate(StunPeek.LARGEST_ANSWER.bytes)

        /** The addresses of this host that were asked at, when the port is on all of them. There are few. */
        private val askedAt = ArrayList<IpAddress>()
        private val ways = ArrayList<SendWay>()

        fun route(datagram: ReceivedDatagram) {
            val d = datagram.unguarded()
            val at = d.position()
            val length = d.remaining()
            if (length == 0) return
            val peer = datagram.peer
            val on = datagram.localAddress.fold(known = { it }, unknown = { PortSlots.NO_ADDRESS })
            val session =
                if (d.u8(at) <= STUN_LAST_FIRST_BYTE) {
                    when (peek.read(d, at, length)) {
                        StunKind.Check -> routes.find(peek.userA, peek.userB, peek.userC)
                        StunKind.Answer -> routes.find(peek.idA, peek.idB, TRANSACTION)
                        StunKind.Indication -> byAddress(peer)
                        StunKind.Question -> return tell(peer, on)
                        StunKind.Other -> nobody
                    }
                } else {
                    byAddress(peer)
                }
            if (session.isNobody) nobodys.incrementAndFetch() else session.deliver(d, peer, on)
        }

        private fun byAddress(peer: SocketAddress): PortSession {
            val v4 = v4Of(peer.ip)
            if (v4 != NOT_V4) return routes.find(0, v4, addressKind(PeerFamily.V4, peer.port.number))
            val ip = peer.ip as IpAddress.V6
            return routes.find(ip.hi, ip.lo, addressKind(PeerFamily.V6, peer.port.number))
        }

        /** Tells [peer] where it is seen, once for each time it asks. An answer that finds no room is lost, and it asks again. */
        private fun tell(
            peer: SocketAddress,
            on: SocketAddress,
        ) {
            StunPeek.answer(peek, peer, answer)
            gate.send(peer, answer, wayFrom(on))
        }

        private fun wayFrom(on: SocketAddress): SendWay {
            if (on === PortSlots.NO_ADDRESS || !(anyV4 || anyV6)) return SendWay.Default
            for (i in askedAt.indices) if (askedAt[i] == on.ip) return ways[i]
            if (askedAt.size == MOST_OWN_ADDRESSES) return SendWay.Default
            askedAt += on.ip
            return channel.way(on.ip, EndFragmentation.Allowed).also { ways += it }
        }

        fun release() = answer.freeIfNeeded()
    }

    internal companion object {
        private const val OPEN = 0
        private const val OVER = 1
        const val STUN_LAST_FIRST_BYTE = 3
        private const val TRANSACTION = KEY_TRANSACTION shl KIND_SHIFT

        /** As many as a machine has ports, which is what the same sessions would need without this. */
        const val MOST_SESSIONS = 65_536

        /**
         * A peer behind a symmetric NAT shows one for each of our addresses, one that moves another one each time, and one with many interfaces tries them
         * all, 50 a second: the first that works is to stay until data has come from it.
         */
        const val MOST_ADDRESSES = 32

        /** Questions whose answer is awaited: more than are asked in the longest round trip there is. */
        const val MOST_ASKED = 32

        /** Datagrams that wait for one session, as many as the memory of a socket holds of large ones. */
        const val MOST_WAITING = 128

        /**
         * One session takes at most an eighth of the room that is left, so the more of them have much waiting, the less each may have, and there is
         * always some left: for a session that has nothing waiting, and for a send that finds the port taken.
         */
        const val SHARE_OF_WHAT_IS_LEFT = 8

        /** For all sessions together, 6 MB when all are taken. */
        const val SLOTS = 4096

        /** What a session's loop reads into ([com.ditchoom.io.datagram.DatagramSlots.Standard]): a whole Ethernet frame. */
        const val SLOT_BYTES = 1500

        private const val MOST_OWN_ADDRESSES = 32

        private val TOO_LARGE = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown)
        private val NO_ROUTE = RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Host)

        fun addressKind(
            family: PeerFamily,
            port: Int,
        ): Long = (KEY_ADDRESS shl KIND_SHIFT) or (family.ordinal.toLong() shl 16) or port.toLong()
    }
}

/** Whether this key's address is [ip]. */
internal fun PeerKey.isAt(ip: IpAddress): Boolean {
    val v4 = v4Of(ip)
    return if (v4 !=
        NOT_V4
    ) {
        family == PeerFamily.V4 && lo == v4
    } else {
        family == PeerFamily.V6 && ip is IpAddress.V6 && hi == ip.hi && lo == ip.lo
    }
}

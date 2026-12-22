@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.JdkDatagramEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.IOException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import kotlin.time.Duration

/** The JDK's `DatagramChannel`: no native library, and its channel is what a selector waits on. */
internal actual fun udpEngine(factory: BufferFactory): DatagramEngine = JdkDatagramEngine(factory)

// A view of the I/O pool without its limit of 64: a waiting loop holds its thread, and the 65th must not wait for one.
internal actual val blockingThreads: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE)

internal actual fun openLinkPoller(): PollerOpened =
    try {
        PollerOpened.Opened(SelectorPoller(Selector.open()))
    } catch (
        @Suppress("SwallowedException") e: IOException,
    ) {
        PollerOpened.Refused(DatagramRefusal.LinkRefusal.Broken.Io)
    }

/**
 * A [Selector] over the links' channels. [Selector.wakeup] is what [signal] needs: it ends a select that runs, or the next one.
 *
 * Never [Selector.selectNow] here: it uses up a wakeup without saying that there was one.
 */
internal class SelectorPoller(
    private val selector: Selector,
) : LinkPoller {
    private class Entry(
        val link: DatagramLink,
        val key: SelectionKey,
    ) {
        var interest = SelectionKey.OP_READ
    }

    private val entries = ArrayList<Entry>()

    override fun watch(link: DatagramLink): Watched {
        val waits = link.waits as? LinkWaits.Channel ?: return Watched.NotThisWay
        entries += Entry(link, waits.channel.channel().register(selector, SelectionKey.OP_READ))
        return Watched.Yes
    }

    override fun unwatch(link: DatagramLink) {
        val at = entries.indexOfFirst { it.link === link }
        if (at >= 0) entries.removeAt(at).key.cancel()
    }

    override fun block(atMost: Duration) {
        for (i in entries.indices) {
            val entry = entries[i]
            val full = entry.link.roomWake == RoomWake.Signalled && entry.link.sendWait == SendWait.SocketFull
            val interest = if (full) SelectionKey.OP_READ or SelectionKey.OP_WRITE else SelectionKey.OP_READ
            if (interest != entry.interest) {
                entry.key.interestOps(interest)
                entry.interest = interest
            }
        }
        // select(0) is for ever, so a short wait is a whole millisecond.
        if (atMost.isInfinite()) selector.select() else selector.select(maxOf(1L, atMost.wholeMillisUp()))
        selector.selectedKeys().clear()
    }

    override fun signal() {
        selector.wakeup()
    }

    /** Deregisters every channel, which is when a closed one gives its port back. A wakeup of a closed selector does nothing. */
    override fun close() = selector.close()

    override fun release(): Unit = Unit
}

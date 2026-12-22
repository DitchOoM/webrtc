@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendWait
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.EMFILE
import platform.posix.ENFILE
import platform.posix.FD_CLOEXEC
import platform.posix.F_SETFD
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.POLLIN
import platform.posix.POLLOUT
import platform.posix.close
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.write
import kotlin.time.Duration

// A view of the I/O pool without its limit of 64: a waiting loop holds its thread, and the 65th must not wait for one.
internal actual val blockingThreads: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE)

internal actual fun openLinkPoller(): PollerOpened =
    memScoped {
        val ends = allocArray<IntVar>(2)
        if (pipe(ends) != 0) {
            return PollerOpened.Refused(
                when (val code = errno) {
                    EMFILE -> DatagramRefusal.Descriptors.Process
                    ENFILE -> DatagramRefusal.Descriptors.System
                    else -> DatagramRefusal.LinkRefusal.Broken.Os(code)
                },
            )
        }
        for (i in 0..1) {
            fcntl(ends[i], F_SETFL, O_NONBLOCK)
            fcntl(ends[i], F_SETFD, FD_CLOEXEC)
        }
        PollerOpened.Opened(DescriptorPoller(ends[0], ends[1]))
    }

/** `poll(2)` over the links' descriptors and a pipe that [signal] writes to: a byte in it ends a poll that runs, or the next one. */
internal class DescriptorPoller(
    private val wakeRead: Int,
    private val wakeWrite: Int,
) : LinkPoller {
    private val links = ArrayList<DatagramLink>()
    private var room = 4
    private var polled: CPointer<pollfd> = nativeHeap.allocArray(room)
    private val drained: CPointer<ByteVar> = nativeHeap.allocArray(DRAIN_BYTES)

    override fun watch(link: DatagramLink): Watched {
        if (link.waits !is LinkWaits.Readiness) return Watched.NotThisWay
        links += link
        if (links.size + 1 > room) {
            nativeHeap.free(polled.rawValue)
            room *= 2
            polled = nativeHeap.allocArray(room)
        }
        return Watched.Yes
    }

    override fun unwatch(link: DatagramLink) {
        val at = links.indexOfFirst { it === link }
        if (at >= 0) links.removeAt(at)
    }

    override fun block(atMost: Duration) {
        ask(0, wakeRead, POLLIN)
        for (i in links.indices) {
            val link = links[i]
            val full = link.roomWake == RoomWake.Signalled && link.sendWait == SendWait.SocketFull
            ask(i + 1, (link.waits as LinkWaits.Readiness).fd, if (full) POLLIN or POLLOUT else POLLIN)
        }
        val millis = if (atMost.isInfinite()) -1 else atMost.wholeMillisUp().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val ready = poll(polled, (links.size + 1).convert(), millis)
        if (ready < 0) {
            val code = errno
            check(code == EINTR || code == EAGAIN) { "poll failed: errno $code" }
        } else if (polled[0].revents.toInt() != 0) {
            while (read(wakeRead, drained, DRAIN_BYTES.convert()) > 0) Unit
        }
    }

    private fun ask(
        at: Int,
        descriptor: Int,
        what: Int,
    ) {
        val entry = polled[at]
        entry.fd = descriptor
        entry.events = what.toShort()
        entry.revents = 0
    }

    override fun signal() {
        memScoped {
            val one = alloc<ByteVar>()
            // A full pipe refuses the byte and is readable already.
            write(wakeWrite, one.ptr, 1.convert())
        }
    }

    override fun close() {
        links.clear()
        nativeHeap.free(polled.rawValue)
        nativeHeap.free(drained.rawValue)
    }

    override fun release() {
        close(wakeRead)
        close(wakeWrite)
    }

    private companion object {
        const val DRAIN_BYTES = 64
    }
}

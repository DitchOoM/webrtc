@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.InternalDatagramLoopApi
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineDispatcher

/**
 * One loop's blocking wait on its sockets: a `Selector` on the JVM and Android, `poll(2)` elsewhere. The loop calls every member, one
 * at a time, except [signal].
 */
internal interface LinkPoller : Wakeable {
    /** Waits on [link] from the next [block] on. */
    fun watch(link: DatagramLink): Watched

    /** Before [link] is closed: it is not waited on any more. */
    fun unwatch(link: DatagramLink)

    /**
     * Blocks this thread until a watched link has something to read, or room for what it would not take, until [signal], or for [atMost]
     * ([Duration.INFINITE]: for as long as it takes). May return early. [atMost] is positive.
     */
    fun block(atMost: Duration)

    /** The loop has ended. [release] follows, now or when the last [signal] is out. */
    fun close()
}

/** What [LinkPoller.watch] did. */
internal enum class Watched {
    Yes,

    /** The link says it is waited on in a way this platform's poller does not have. */
    NotThisWay,
}

/** What [openLinkPoller] did. */
internal sealed interface PollerOpened {
    class Opened(
        val poller: LinkPoller,
    ) : PollerOpened

    /** The system gave nothing to wait with. */
    class Refused(
        val why: DatagramRefusal,
    ) : PollerOpened
}

internal expect fun openLinkPoller(): PollerOpened

/** What opens this platform's UDP sockets, with [factory] for their scratch memory. */
internal expect fun udpEngine(factory: BufferFactory): DatagramEngine

/** Threads that may block for as long as a loop has nothing to do: one per waiting loop, never the application's own. */
internal expect val blockingThreads: CoroutineDispatcher

/** [this] in whole milliseconds, rounded up so that a wait does not end before its time and begin again. */
internal fun Duration.wholeMillisUp(): Long {
    val millis = inWholeMilliseconds
    return if (inWholeNanoseconds > millis * NANOS_PER_MILLI) millis + 1 else millis
}

private const val NANOS_PER_MILLI = 1_000_000L

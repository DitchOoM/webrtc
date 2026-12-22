package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Via
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/**
 * Where a session's local ends come from: the operating system's UDP sockets, or a virtual network on a test's clock. Everything
 * above this interface is the same on both.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalIceApi::class)
@InternalIceApi
public interface IceNetwork {
    /** What one loop opens its ends through and waits on. */
    @InternalIceApi
    public fun enter(): LoopNetwork

    /**
     * Where a session is made and its descriptions are written, on top of the caller's context: keys, the first random numbers and the first use
     * of a library take time and files, which an application's main thread has not.
     */
    @InternalIceApi
    public val setup: CoroutineContext get() = EmptyCoroutineContext

    /** The interfaces or the routes have changed: what was remembered of them (how large a datagram may be, for example) is asked again. From any thread. */
    @InternalIceApi
    public fun networkChanged(): Unit = Unit
}

/** One loop's side of an [IceNetwork]. The loop calls every member, except [wake]. */
@InternalIceApi
public interface LoopNetwork {
    /**
     * Where the loop runs, on top of its scope's context. A network whose calls must not be made on just any thread names its own
     * dispatcher here: an application's scope is often its main thread's, where Android makes every use of a socket an exception.
     */
    public val context: CoroutineContext get() = EmptyCoroutineContext

    /** The network's clock: the only one a session has. */
    public fun now(): Nanos

    /**
     * Opens a UDP end at [at]; port 0 lets the system choose, and [EndOpened.Opened.local] tells which it chose. [fragmentation] holds for
     * everything the end sends.
     */
    public fun open(
        at: TransportAddress,
        fragmentation: EndFragmentation,
    ): EndOpened

    /**
     * Opens an end on [port] that receives what is sent to [group] as well as what is sent to it, and shares the port with other
     * programs of this host. It may hear what it sends to the group itself: others on this host are to hear it.
     */
    public fun openGroup(
        group: IpAddress,
        port: UShort,
    ): GroupOpened

    /** Returns when an end opened here has news, when [wake] was called, or when [until] has come. May return early. */
    public suspend fun park(until: DatagramWake)

    /** Ends the current [park], or the next one when none is running. Any thread. */
    public fun wake()

    /** The loop has ended and its links are closed. */
    public fun close()
}

/** Whether a router may cut what an end sends, and the receiver put it together again. */
@InternalIceApi
public enum class EndFragmentation {
    /** As the system does by itself. A datagram larger than the way takes still arrives, in pieces, where nothing filters them. */
    Allowed,

    /**
     * It is refused or lost instead. Whoever measures the way by what arrives needs this (RFC 8899 section 3): a probe that arrives in
     * pieces says that the way takes a size it does not take.
     */
    Forbidden,
}

/** What [LoopNetwork.open] did. */
@InternalIceApi
public sealed interface EndOpened {
    @InternalIceApi
    public class Opened(
        public val local: TransportAddress,
        public val link: DatagramLink,
    ) : EndOpened

    @InternalIceApi
    public class Refused(
        public val why: DatagramRefusal,
    ) : EndOpened
}

/** What [LoopNetwork.openGroup] did. */
@InternalIceApi
public sealed interface GroupOpened {
    @InternalIceApi
    public class Opened(
        public val local: TransportAddress,
        public val link: DatagramLink,
        public val reach: GroupReach,
    ) : GroupOpened

    @InternalIceApi
    public class Refused(
        public val why: DatagramRefusal,
    ) : GroupOpened
}

/** Where a group's end is a member. The loop calls it. */
@InternalIceApi
public interface GroupReach {
    /**
     * The interfaces the group is heard on now, after joining it on those that came and leaving those that went. A datagram to the
     * group names one of them, so reaching all of the group takes one datagram for each.
     */
    public fun interfaces(): List<Via>

    /** Whether [address] was one of this host's when [interfaces] was last asked: the end hears what this host sends as well. */
    public fun isThisHost(address: IpAddress): Boolean

    /** The interface of this host that has [address], or [Via.Unknown] when none has. */
    public fun interfaceOf(address: IpAddress): Via
}

/** The one door into a loop from other threads. */
@InternalIceApi
public interface DatagramLoop {
    /** Runs [command] on the loop before its next turn, or tells it that the loop has ended ([LoopCommand.ended]). */
    public fun post(command: LoopCommand)

    /** Begins the loop's ending; [join] waits for it. */
    public fun stop()

    /** Returns when the loop has ended and closed its links. */
    public suspend fun join()
}

/** Something to do on the loop's thread, between two turns. */
@InternalIceApi
public fun interface LoopCommand {
    public fun run(
        host: DatagramHost,
        now: Nanos,
    )

    /** The loop ended before the command was done, and it never will be: it did not run, or threw. */
    public fun ended() {}
}

/** How a loop's machine says goodbye. A loop ends the same way whether it was stopped or its scope was cancelled. */
@InternalIceApi
public interface LoopEnding {
    /** The longest the goodbye may take. */
    public val budget: Duration

    /** Begins the goodbye. */
    public fun begin(now: Nanos)

    /** Whether nothing is left to say. */
    public fun isOver(): Boolean

    /** The machine threw [cause] and is not turned again: no goodbye, only [release]. The loop's scope does not hear of it. */
    public fun failed(cause: Throwable) {}

    /** A step of the end itself threw [cause]: a link, [release], a waiter. The other steps are still taken. */
    public fun closingFailed(cause: Throwable) {}

    /** The links are closed and the machine is not called again. */
    public fun release()

    /** Nothing to say. */
    @InternalIceApi
    public object AtOnce : LoopEnding {
        override val budget: Duration get() = Duration.ZERO

        override fun begin(now: Nanos): Unit = Unit

        override fun isOver(): Boolean = true

        override fun release(): Unit = Unit
    }
}

/** What a loop drives: [machine], and how it says goodbye. */
@InternalIceApi
public class Driven(
    public val machine: DatagramMachine,
    public val ending: LoopEnding = LoopEnding.AtOnce,
)

/**
 * Starts the one coroutine that drives what [build] makes: run what was posted, turn the host, wait. [build] is given the loop it
 * will run on, and is called before the first turn. When [scope] is cancelled or [DatagramLoop.stop] is called, the loop goes on,
 * bounded by [LoopEnding.budget], until the ending is over, and then closes its links.
 */
@InternalIceApi
@OptIn(ExperimentalCoroutinesApi::class)
public fun driveDatagrams(
    scope: CoroutineScope,
    network: LoopNetwork,
    factory: BufferFactory,
    build: (DatagramLoop) -> Driven,
): DatagramLoop {
    val loop = DrivenLoop(network)
    val driven =
        try {
            build(loop)
        } catch (
            @Suppress("TooGenericExceptionCaught") threw: Throwable,
        ) {
            network.close()
            throw threw
        }
    val host = DatagramHost(driven.machine, factory)
    // Atomic: a scope cancelled before the first turn still ends the machine and gives its memory back.
    loop.job = scope.launch(network.context, CoroutineStart.ATOMIC) { loop.run(host, driven.ending) }
    return loop
}

private class DrivenLoop(
    private val network: LoopNetwork,
) : DatagramLoop {
    lateinit var job: Job
    private val commands = Channel<LoopCommand>(Channel.UNLIMITED)

    override fun post(command: LoopCommand) {
        if (commands.trySend(command).isSuccess) network.wake() else command.ended()
    }

    override fun stop() = job.cancel()

    override suspend fun join() = job.join()

    suspend fun run(
        host: DatagramHost,
        ending: LoopEnding,
    ) {
        try {
            live(host, ending)
        } catch (
            @Suppress("TooGenericExceptionCaught") threw: Throwable,
        ) {
            attempt({}) { ending.failed(threw) }
        } finally {
            close(host, ending)
        }
    }

    private suspend fun live(
        host: DatagramHost,
        ending: LoopEnding,
    ) {
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                network.park(turn(host))
            }
        } catch (_: CancellationException) {
            withContext(NonCancellable) { goodbye(host, ending) }
        }
    }

    private fun turn(host: DatagramHost): DatagramWake {
        while (true) carryOut(commands.tryReceive().getOrNull() ?: break, host)
        return host.turn(network.now())
    }

    /** What [command] throws ends the loop. Whoever waits for the command hears of the end first: it is in no queue any more. */
    private fun carryOut(
        command: LoopCommand,
        host: DatagramHost,
    ) {
        try {
            command.run(host, network.now())
        } catch (
            @Suppress("TooGenericExceptionCaught") threw: Throwable,
        ) {
            attempt({}) { command.ended() }
            throw threw
        }
    }

    private suspend fun goodbye(
        host: DatagramHost,
        ending: LoopEnding,
    ) {
        val start = network.now()
        val until = Nanos(start.raw + ending.budget.inWholeNanoseconds)
        ending.begin(start)
        while (true) {
            val wake = turn(host)
            if (ending.isOver() || network.now().raw >= until.raw) break
            network.park(wake.earlier(DatagramWake.at(until)))
        }
    }

    private fun close(
        host: DatagramHost,
        ending: LoopEnding,
    ) {
        val tell: (Throwable) -> Unit = { threw -> attempt({}) { ending.closingFailed(threw) } }
        attempt(tell) { host.close(network.now()) }
        attempt(tell) { ending.release() }
        commands.close()
        while (true) {
            val unanswered = commands.tryReceive().getOrNull() ?: break
            attempt(tell) { unanswered.ended() }
        }
        attempt(tell) { network.close() }
    }

    /** One step of the end. Whatever it throws goes to [tell], and the next step is taken. */
    private inline fun attempt(
        tell: (Throwable) -> Unit,
        step: () -> Unit,
    ) {
        try {
            step()
        } catch (
            @Suppress("TooGenericExceptionCaught") threw: Throwable,
        ) {
            tell(threw)
        }
    }
}

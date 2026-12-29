package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Via
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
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

    /** Nothing uses it any more: what it kept for its loops goes. From any thread. */
    @InternalIceApi
    public fun close(): Unit = Unit

    /**
     * [close], and returns once all of that is given back, or at the limit of [how]. After [ShutdownReport.Clean] the memory this network was given is
     * its owner's alone again.
     */
    @InternalIceApi
    public suspend fun close(how: Shutdown): ShutdownReport {
        close()
        return ShutdownReport.Clean
    }
}

/** One machine's side of an [IceNetwork]. The loop calls every member. It is one of two kinds, by who turns the machine: see [driveDatagrams]. */
@InternalIceApi
public sealed interface LoopNetwork {
    /** The network's clock: the only one a session has. */
    public fun now(): Nanos

    /** What the session on this loop tells of who may reach it. */
    public val routes: PortRoutes get() = PortRoutes.OwnSockets

    /**
     * Which network has [address], a host's that has [interfaces]. A system that has a table of routes for each network says it itself (Android), and
     * elsewhere it is the interface. It does not wait.
     */
    public fun networkOf(
        address: IpAddress,
        interfaces: List<LocalInterface>,
    ): AddressNetwork = interfaces.networkOf(address)

    /**
     * Another object each time something was heard on which [EndHome.mayStand] depends. Read at every flush: it makes nothing while it is the same one, and it
     * does not wait.
     */
    public val heard: Any get() = EndHome

    /**
     * Opens a UDP end at [at]; port 0 leaves the choice to the network, and [EndOpened.Opened.local] tells what it was. [fragmentation] holds for
     * everything the end sends. It sends by the network that has its address, whichever one the system prefers now or later, where the system can be
     * told so.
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

    /** The loop has ended and its links are closed. */
    public fun close()
}

/** A coroutine of the session's scope turns the machine, and waits here: how a network of a test keeps to the test's clock. */
@InternalIceApi
public interface ParkedLoop : LoopNetwork {
    /** Returns when an end opened here has news, when [wake] was called, or when [until] has come. May return early. */
    public suspend fun park(until: DatagramWake)

    /** Ends the current [park], or the next one when none is running. Any thread. */
    public fun wake()
}

/** The network turns the machine itself, on a thread it shares with others: a session holds no thread of its own. */
@InternalIceApi
public interface HostingLoop : LoopNetwork {
    /** Puts [machine] on a thread, where it stays. [ended] is told once, on that thread, when it is over and its links are closed. */
    public fun host(
        machine: DatagramMachine,
        ended: (HostedEnd) -> Unit,
    ): HostedMachine
}

/** The door to a machine on a [HostingLoop]. Any thread. */
@InternalIceApi
public interface HostedMachine {
    /** Runs [command] on the machine's thread and flushes the machine after it, or tells it that there is no machine any more. */
    public fun post(command: LoopCommand)

    /** Flushes the machine soon. Calls that come before it does count as one, and none of them makes anything. */
    public fun wake()

    /** Ends the machine. From inside its own flush, what that flush wrote still goes to the sockets. */
    public fun close()
}

/** How a machine on a [HostingLoop] ended. */
@InternalIceApi
public sealed interface HostedEnd {
    @InternalIceApi
    public data object Closed : HostedEnd

    /** The machine, a command or the thread's own wait threw [cause]. */
    @InternalIceApi
    public class Threw(
        public val cause: Throwable,
    ) : HostedEnd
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
        public val home: EndHome = EndHome.Routes,
    ) : EndOpened

    /** There is no end, for [refusal]. */
    @InternalIceApi
    public sealed interface None : EndOpened {
        public val refusal: NetworkRefusal
    }

    /** The system said no. */
    @InternalIceApi
    public class Refused(
        public val why: DatagramRefusal,
    ) : None {
        override val refusal: NetworkRefusal get() = why.asNetworkRefusal()
    }

    /** The application's choice of networks leaves the address out, or a VPN is up that nothing may go around. The system was not asked. */
    @InternalIceApi
    public class NotAllowed(
        override val refusal: NetworkRefusal,
    ) : None

    /** Every port that may be used there is taken. */
    @InternalIceApi
    public class NoPortFree(
        public val among: IcePorts.Range,
    ) : None {
        override val refusal: NetworkRefusal get() = NetworkRefusal.NoPortFree(among)
    }
}

/** The network an end sends by, which an open end cannot leave. */
@InternalIceApi
public fun interface EndHome {
    /**
     * Whether another network has the end's address now, so that only a new end on the same address and port reaches anybody. A phone that finds its Wi-Fi
     * again has the address it had, on what is another network to its system. The loop calls it.
     */
    public fun hasLostTheAddress(): Boolean

    /** Whether the end may still be sent from: not on a network beside a VPN that has come up since, unless the connection may go around it. The loop calls it. */
    public fun mayStand(): Boolean = true

    @InternalIceApi
    public companion object {
        /** The system's routes decide for each datagram. */
        public val Routes: EndHome = EndHome { false }
    }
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

    /** Flushes the machine soon: something it reads for itself is new. Calls that come before it does count as one. */
    public fun wake()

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
 * Drives what [build] makes: run what was posted, turn the host, wait. [build] is given the loop it will run on, and is called before the first
 * turn. When [scope] is cancelled or [DatagramLoop.stop] is called, the loop goes on, bounded by [LoopEnding.budget], until the ending is over, and
 * then closes its links. [scope] ends after that. On a [ParkedLoop] one coroutine of [scope] does it; on a [HostingLoop] the network does, and a
 * coroutine only waits for the end.
 */
@InternalIceApi
@OptIn(ExperimentalCoroutinesApi::class)
public fun driveDatagrams(
    scope: CoroutineScope,
    network: LoopNetwork,
    factory: BufferFactory,
    build: (DatagramLoop) -> Driven,
): DatagramLoop =
    when (network) {
        is ParkedLoop -> driveInScope(scope, network, factory, build)
        is HostingLoop -> hostOutside(scope, network, build)
    }

@OptIn(ExperimentalCoroutinesApi::class)
private fun driveInScope(
    scope: CoroutineScope,
    network: ParkedLoop,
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
    loop.job = scope.launch(start = CoroutineStart.ATOMIC) { loop.run(host, driven.ending) }
    return loop
}

private class DrivenLoop(
    private val network: ParkedLoop,
) : DatagramLoop {
    lateinit var job: Job
    private val commands = Channel<LoopCommand>(Channel.UNLIMITED)

    override fun post(command: LoopCommand) {
        if (commands.trySend(command).isSuccess) network.wake() else command.ended()
    }

    override fun wake() = network.wake()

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

private fun hostOutside(
    scope: CoroutineScope,
    network: HostingLoop,
    build: (DatagramLoop) -> Driven,
): DatagramLoop {
    val loop = OutsideLoop()
    val driven =
        try {
            build(loop)
        } catch (
            @Suppress("TooGenericExceptionCaught") threw: Throwable,
        ) {
            network.close()
            throw threw
        }
    val machine = SayingGoodbye(driven.machine, driven.ending) { loop.hosted.close() }
    loop.hosted =
        network.host(machine) { how ->
            val tell: (Throwable) -> Unit = { threw -> attempt({}) { driven.ending.closingFailed(threw) } }
            if (how is HostedEnd.Threw) attempt({}) { driven.ending.failed(how.cause) }
            attempt(tell) { driven.ending.release() }
            attempt(tell) { network.close() }
            loop.over.complete(Unit)
        }
    // Undispatched: a scope that was cancelled before still ends the machine, and waits for it. Unconfined: whoever stops the loop may be holding
    // the scope's own thread until it has ended (`runBlocking { pc.close() }` on a main thread), so the goodbye must not wait for that thread.
    loop.job = scope.launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { loop.live(machine) } // UnseamedEntropy: see above
    return loop
}

private class OutsideLoop : DatagramLoop {
    lateinit var hosted: HostedMachine
    lateinit var job: Job
    val over = CompletableDeferred<Unit>()

    override fun post(command: LoopCommand) = hosted.post(command)

    override fun wake() = hosted.wake()

    override fun stop() = job.cancel()

    override suspend fun join() = job.join()

    suspend fun live(machine: SayingGoodbye) {
        try {
            over.await()
        } catch (_: CancellationException) {
            hosted.post { _, now -> machine.leave(now) }
            withContext(NonCancellable) { over.await() }
        }
    }
}

/** [inner], and once it is to [leave] its goodbye: for as long as [ending] says, and then [close] in the flush that wrote its last word. */
internal class SayingGoodbye(
    private val inner: DatagramMachine,
    private val ending: LoopEnding,
    private val close: () -> Unit,
) : DatagramMachine by inner {
    private sealed interface Stay {
        data object On : Stay

        class Until(
            val time: Nanos,
        ) : Stay
    }

    private var stay: Stay = Stay.On

    fun leave(now: Nanos) {
        if (stay != Stay.On) return
        stay = Stay.Until(Nanos(now.raw + ending.budget.inWholeNanoseconds))
        ending.begin(now)
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val wake = inner.onFlush(out, now)
        val until = (stay as? Stay.Until)?.time ?: return wake
        if (ending.isOver() || now.raw >= until.raw) close()
        return wake.earlier(DatagramWake.at(until))
    }
}

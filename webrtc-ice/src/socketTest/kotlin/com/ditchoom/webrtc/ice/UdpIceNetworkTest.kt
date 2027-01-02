@file:OptIn(ExperimentalAtomicApi::class, InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.AroundVpn
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.deterministic
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.LinkAdded
import com.ditchoom.outcome.End
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.shutdownReportOf
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.DatagramLoops
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.Opened
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.StunClientMachine
import com.ditchoom.webrtc.stun.StunResult
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** [UdpIceNetwork] on this platform's own sockets. What hangs is found by the watchdog, and nothing else depends on time. */
class UdpIceNetworkTest {
    private val factory = BufferFactory.deterministic()
    private val loopback = TransportAddress(IpAddress.V4(0x7F000001u), 0u)

    /** [test] with a network, which is closed whatever comes of it. */
    private fun check(
        network: UdpIceNetwork = UdpIceNetwork(factory),
        test: suspend CoroutineScope.(UdpIceNetwork) -> Unit,
    ) = runBlocking(Dispatchers.Default) {
        try {
            withTimeout(WATCHDOG) { test(network) }
        } finally {
            network.close()
        }
    }

    /** A machine on an end of its own, driven as a session is. */
    private class Driving<M : DatagramMachine>(
        scope: CoroutineScope,
        network: UdpIceNetwork,
        at: TransportAddress,
        factory: BufferFactory,
        ending: (M) -> LoopEnding = { LoopEnding.AtOnce },
        make: (TransportAddress) -> M,
    ) {
        private val ends = network.enter()
        val end = assertIs<EndOpened.Opened>(ends.open(at, EndFragmentation.Allowed))
        val machine = make(end.local)
        val loop = driveDatagrams(scope, ends, factory) { Driven(machine, ending(machine)) }

        init {
            loop.post(LoopCommand { host, _ -> check(host.add(end.local.toPeerKey(), end.link) == LinkAdded.Added) })
        }

        suspend fun <T> onLoop(run: (DatagramHost, Nanos) -> T): T {
            val done = CompletableDeferred<T>()
            loop.post(LoopCommand { host, now -> done.complete(run(host, now)) })
            return done.await()
        }
    }

    private suspend fun CoroutineScope.askedAndAnswered(
        network: UdpIceNetwork,
        server: TransportAddress,
    ) {
        val client = Driving(this, network, loopback, factory) { StunClientMachine(it.toPeerKey()) }
        client.onLoop { _, _ -> client.machine.bindingRequest(server.toPeerKey()) }
        while (client.onLoop { _, _ -> client.machine.results.isEmpty() }) yield()
        assertEquals(client.end.local, assertIs<StunResult.Done>(client.onLoop { _, _ -> client.machine.results.single() }).mapped)
        client.loop.stop()
        client.loop.join()
    }

    /** Many more machines than threads, all at the same time. */
    @Test
    fun anyNumberOfMachinesShareAFewThreads() {
        val loops = loopsOfThisHost(factory)
        check(UdpIceNetwork(lazyOf(loops))) { network ->
            val servers = List(40) { Driving(this, network, loopback, factory) { StunServerMachine() } }
            assertEquals(2, loops.running)
            for (server in servers) askedAndAnswered(network, server.end.local)
            for (server in servers) server.loop.stop()
            for (server in servers) server.loop.join()
        }
    }

    /** Writes one datagram when it is asked to leave, and is through when it is written. */
    private class LastWord(
        private val to: TransportAddress,
        local: TransportAddress,
        private val inner: PayloadPeer = PayloadPeer(local.toPeerKey(), to.toPeerKey()),
    ) : DatagramMachine by inner {
        private var said = false

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = inner.onFlush(out, now)

        val goodbye =
            object : LoopEnding {
                override val budget: Duration get() = 10.seconds

                override fun begin(now: Nanos) {
                    inner.send(byteArrayOf(7))
                    said = true
                }

                override fun isOver(): Boolean = said

                override fun release() = released.complete(Unit).let { }
            }
        val released = CompletableDeferred<Unit>()
    }

    @Test
    fun theLastWordOfASessionStillLeavesAndItsScopeEndsAfterIt() =
        check { network ->
            val heard = Driving(this, network, loopback, factory) { PayloadPeer(it.toPeerKey(), it.toPeerKey()) }
            val job = Job(coroutineContext.job)
            val leaving = Driving(this + job, network, loopback, factory, { it.goodbye }) { LastWord(heard.end.local, it) }
            leaving.onLoop { _, _ -> }
            job.cancel()
            job.join()
            assertEquals(Unit, leaving.machine.released.await())
            while (heard.onLoop { _, _ -> heard.machine.received.isEmpty() }) yield()
            assertEquals(
                listOf<Byte>(7),
                heard.machine.received
                    .single()
                    .bytes
                    .toList(),
            )
            heard.loop.stop()
            heard.loop.join()
        }

    /** What one machine throws is its own end: its scope goes on, and so do the machines beside it. */
    @Test
    fun aMachineThatThrowsEndsAloneAndIsToldWhy() =
        check { network ->
            val beside = List(8) { Driving(this, network, loopback, factory) { StunServerMachine() } }
            val why = IllegalStateException("on purpose")
            val told = CompletableDeferred<Throwable>()
            val released = CompletableDeferred<Unit>()
            val broken =
                Driving(this, network, loopback, factory, {
                    object : LoopEnding by LoopEnding.AtOnce {
                        override fun failed(cause: Throwable) {
                            told.complete(cause)
                        }

                        override fun release() {
                            released.complete(Unit)
                        }
                    }
                }) { StunServerMachine() }
            val unanswered = CompletableDeferred<Unit>()
            broken.loop.post(
                object : LoopCommand {
                    override fun run(
                        host: DatagramHost,
                        now: Nanos,
                    ) = throw why

                    override fun ended() {
                        unanswered.complete(Unit)
                    }
                },
            )
            broken.loop.join()
            assertSame(why, told.await())
            released.await()
            unanswered.await()
            val late = CompletableDeferred<Unit>()
            broken.loop.post(
                object : LoopCommand {
                    override fun run(
                        host: DatagramHost,
                        now: Nanos,
                    ) = error("there is no machine")

                    override fun ended() {
                        late.complete(Unit)
                    }
                },
            )
            late.await()
            for (server in beside) askedAndAnswered(network, server.end.local)
            for (server in beside) server.loop.stop()
            for (server in beside) server.loop.join()
        }

    @Test
    fun aScopeThatEndedBeforeStillGivesTheMachineBack() =
        check { network ->
            val job = Job(coroutineContext.job).also { it.cancel() }
            val machine = Driving(this + job, network, loopback, factory, { it.goodbye }) { LastWord(loopback, it) }
            machine.loop.join()
            machine.machine.released.await()
        }

    /** Any number of wakes while the thread is busy are one flush, and the next one after it is another. */
    @Test
    fun wakesThatComeBeforeTheFlushAreOne() =
        check { network ->
            val flushes = Counting()
            val one = Driving(this, network, loopback, factory) { flushes }
            one.onLoop { _, _ -> }
            val held = CompletableDeferred<Unit>()
            val go = Job()
            one.loop.post(
                LoopCommand { _, _ ->
                    held.complete(Unit)
                    runBlocking { go.join() }
                },
            )
            held.await()
            val before = flushes.count
            repeat(1_000) { one.loop.wake() }
            go.complete()
            one.onLoop { _, _ -> }
            one.onLoop { _, _ -> }
            val after = one.onLoop { _, _ -> flushes.count }
            assertTrue(after - before in 1..6, "$before, then $after")
            one.loop.wake()
            while (one.onLoop { _, _ -> flushes.count } == after) yield()
            one.loop.stop()
            one.loop.join()
        }

    private class Counting(
        private val inner: StunServerMachine = StunServerMachine(),
    ) : DatagramMachine by inner {
        var count = 0
            private set

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = inner.onFlush(out, now).also { count++ }
    }

    @Test
    fun closingTheNetworkEndsWhatStillRunsOnIt() =
        check { network ->
            val left = List(5) { Driving(this, network, loopback, factory) { StunServerMachine() } }
            for (l in left) l.onLoop { _, _ -> }
            network.close()
            for (l in left) l.loop.join()
        }

    /** The real engine opens both kinds; that it sets the bit is its own test's business. */
    @Test
    fun anEndIsOpenedWithTheFragmentationItIsAskedFor() {
        val asked = ArrayList<Fragmentation>()
        val real = loopsOfThisHost(factory)
        val watching =
            object : DatagramEngine by real.engine {
                override fun open(spec: LinkSpec): Opened {
                    asked += spec.fragmentation
                    return real.engine.open(spec)
                }
            }
        val loops =
            object : DatagramLoops by real {
                override val engine: DatagramEngine get() = watching
            }
        check(UdpIceNetwork(lazyOf(loops))) { network ->
            val ends = network.enter()
            for (kind in EndFragmentation.entries) assertIs<EndOpened.Opened>(ends.open(loopback, kind)).link.close()
            assertEquals(listOf(Fragmentation.Allowed, Fragmentation.Forbidden), asked)
        }
    }

    /** Its close asks the loops to wait, and has their answer when it returns. */
    @Test
    fun aCloseThatWaitsReturnsWhenItsThreadsHaveGivenEverythingBack() {
        val answered = ArrayList<ShutdownReport>()
        val real = loopsOfThisHost(factory)
        val loops =
            object : DatagramLoops by real {
                override suspend fun close(how: Shutdown): ShutdownReport = real.close(how).also { answered += it }
            }
        check(UdpIceNetwork(lazyOf(loops))) { network ->
            assertEquals<ShutdownReport>(ShutdownReport.Clean.Confirmed, network.close(Shutdown.Immediate))
            assertEquals(listOf<ShutdownReport>(ShutdownReport.Clean.Confirmed), answered)
        }
    }

    private class Left(
        override val why: UnfinishedWhy,
    ) : Unfinished {
        override val at = Where.Link("webrtc")

        override fun describe(out: FactWriter) = Unit
    }

    /** What the loops say they left is the answer, and the limit is the caller's. */
    @Test
    fun whatTheLoopsLeftIsHandedUp() {
        val threw = UnfinishedWhy.CloseFailed(End.Threw(IllegalStateException()))
        val left = shutdownReportOf(listOf(Left(UnfinishedWhy.LimitReached), Left(threw)))
        val asked = ArrayList<Shutdown>()
        val real = loopsOfThisHost(factory)
        val loops =
            object : DatagramLoops by real {
                override suspend fun close(how: Shutdown): ShutdownReport {
                    asked += how
                    real.close(how)
                    return left
                }
            }
        check(UdpIceNetwork(lazyOf(loops))) { network ->
            assertSame(left, network.close(Shutdown.Graceful(3.seconds)))
            assertEquals<List<Shutdown>>(listOf(Shutdown.Graceful(3.seconds)), asked)
        }
    }

    /** The one port of the range is another socket's. */
    @Test
    fun aRangeWithoutAFreePortIsToldAsWhatItIs() =
        check { others ->
            val held = assertIs<EndOpened.Opened>(others.enter().open(loopback, EndFragmentation.Allowed))
            val only = held.local.port.toInt()
            check(UdpIceNetwork(factory, IcePorts.Range(only, only))) { network ->
                val none = assertIs<EndOpened.NoPortFree>(network.enter().open(loopback, EndFragmentation.Allowed))
                assertEquals(IcePorts.Range(only, only), none.among)
            }
            held.link.close()
        }

    /** What the loops read into and write from is the application's to choose, on every system, and it has all of it back. */
    @Test
    fun theLoopsMemoryIsOfTheFactoryTheyWereGiven() {
        val taken = AtomicInt(0)
        val given =
            object : BufferFactory by factory {
                override fun allocate(
                    size: ByteCount,
                    byteOrder: ByteOrder,
                ): PlatformBuffer = factory.allocate(size, byteOrder).also { taken.fetchAndAdd(1) }
            }
        check(UdpIceNetwork(given)) { network ->
            val server = Driving(this, network, loopback, factory) { StunServerMachine() }
            askedAndAnswered(network, server.end.local)
            assertTrue(taken.load() > 0, "the loops took memory of somebody else")
            server.loop.stop()
            server.loop.join()
        }
    }

    @Test
    fun aTakenPortIsRefusedWithItsReason() =
        check { network ->
            val ends = network.enter()
            val first = ends.open(loopback, EndFragmentation.Allowed) as EndOpened.Opened
            assertEquals(DatagramRefusal.Address.InUse, assertIs<EndOpened.Refused>(ends.open(first.local, EndFragmentation.Allowed)).why)
            first.link.close()
        }

    @Test
    fun anAddressThisHostDoesNotHaveIsRefusedWithItsReason() =
        check(UdpIceNetwork(factory, addresses = lazy { HostAddresses.ofTheSystem(around = AroundVpn.Allowed) })) { network ->
            val elsewhere = TransportAddress(IpAddress.V4(0xC0000201u), 0u) // 192.0.2.1, documentation only (RFC 5737)
            assertEquals(
                DatagramRefusal.Address.Unavailable,
                assertIs<EndOpened.Refused>(network.enter().open(elsewhere, EndFragmentation.Allowed)).why,
            )
        }

    private companion object {
        val WATCHDOG = 60.seconds
    }
}

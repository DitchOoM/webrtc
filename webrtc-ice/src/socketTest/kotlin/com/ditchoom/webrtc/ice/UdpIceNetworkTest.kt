@file:OptIn(InternalDatagramLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.LoopWake
import com.ditchoom.io.datagram.RoomWake
import com.ditchoom.io.datagram.SendWait
import com.ditchoom.sansio.Nanos
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.Fragmentation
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
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * [UdpIceNetwork] on this platform's own sockets and its own way of waiting. Every order of a wake and a wait is forced: the poller
 * under test is the platform's, inside one that does something at the moment its thread is about to block. A test whose wake is lost
 * hangs, and only then does the watchdog matter.
 */
class UdpIceNetworkTest {
    private val factory = BufferFactory.deterministic()
    private val loopback = TransportAddress(IpAddress.V4(0x7F000001u), 0u)

    /** The platform's poller, and what happens on the blocking thread right before each block. */
    private class Forced(
        private val real: LinkPoller,
        private val beforeBlock: (Int) -> Unit,
    ) : LinkPoller by real {
        var blocks = 0
            private set
        var ended = 0
            private set

        override fun block(atMost: Duration) {
            beforeBlock(++blocks)
            real.block(atMost)
            ended++
        }
    }

    private class Rig(
        val loop: LoopNetwork,
        val poller: Forced,
    )

    private fun rig(
        engine: DatagramEngine = udpEngine(factory),
        beforeBlock: (Int) -> Unit = {},
    ): Rig {
        val poller = Forced((openLinkPoller() as PollerOpened.Opened).poller, beforeBlock)
        return Rig(UdpIceNetwork(lazyOf(engine), { PollerOpened.Opened(poller) }, blockingThreads, TimeSource.Monotonic).enter(), poller)
    }

    private fun check(test: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(WATCHDOG) { test() } }

    @Test
    fun aWakeBeforeTheParkEndsItWithoutBlocking() =
        check {
            val rig = rig()
            rig.loop.wake()
            rig.loop.park(DatagramWake.Idle)
            assertEquals(0, rig.poller.blocks)
            rig.loop.close()
        }

    @Test
    fun aWakeAfterTheLoopDecidedToBlockAndBeforeItDoesEndsTheBlock() =
        check {
            lateinit var loop: LoopNetwork
            val rig = rig { loop.wake() }
            loop = rig.loop
            assertIs<EndOpened.Opened>(loop.open(loopback, EndFragmentation.Allowed))
            repeat(3) { loop.park(DatagramWake.Idle) }
            assertEquals(3, rig.poller.ended)
            loop.close()
        }

    @Test
    fun aWakeFromAnotherThreadEndsTheBlock() =
        check {
            val blocking = CompletableDeferred<Unit>()
            val rig = rig { blocking.complete(Unit) }
            val parked = launch(Dispatchers.Default) { rig.loop.park(DatagramWake.Idle) }
            blocking.await()
            rig.loop.wake()
            parked.join()
            assertEquals(1, rig.poller.ended)
            rig.loop.close()
        }

    @Test
    fun aCancelledParkEndsItsBlockFirstAndTheNextParkStillWaitsAndWakes() =
        check {
            val blocks = List(2) { CompletableDeferred<Unit>() }
            val rig = rig { n -> if (n <= 2) blocks[n - 1].complete(Unit) }
            val goodbye = CompletableDeferred<Int>()
            val loop =
                launch(Dispatchers.Default) {
                    try {
                        rig.loop.park(DatagramWake.Idle)
                    } finally {
                        goodbye.complete(rig.poller.ended)
                        withContext(NonCancellable) { while (rig.poller.blocks < 2) rig.loop.park(DatagramWake.Idle) }
                    }
                }
            blocks[0].await()
            val cancelled = async { loop.cancelAndJoin() }
            assertEquals(1, goodbye.await(), "the blocking thread is out before the loop goes on")
            blocks[1].await()
            rig.loop.wake()
            cancelled.await()
            assertEquals(2, rig.poller.ended)
            rig.loop.close()
        }

    @Test
    fun aDatagramSentAtTheMomentTheLoopBlocksEndsTheBlock() =
        check {
            lateinit var send: () -> Unit
            val rig = rig { send() }
            val server = (rig.loop.open(loopback, EndFragmentation.Allowed) as EndOpened.Opened)
            val clientLoop = UdpIceNetwork(factory).enter()
            val clientEnd = clientLoop.open(loopback, EndFragmentation.Allowed) as EndOpened.Opened
            val client = StunClientMachine(clientEnd.local.toPeerKey())
            val clientHost = DatagramHost(client, factory)
            clientHost.add(clientEnd.local.toPeerKey(), clientEnd.link)
            val serverHost = DatagramHost(StunServerMachine(), factory)
            serverHost.add(server.local.toPeerKey(), server.link)
            serverHost.turn(rig.loop.now())
            client.bindingRequest(server.local.toPeerKey())
            send = { clientHost.turn(clientLoop.now()) }

            rig.loop.park(DatagramWake.Idle)
            serverHost.turn(rig.loop.now())
            while (client.results.isEmpty()) {
                clientLoop.park(DatagramWake.Idle)
                clientHost.turn(clientLoop.now())
            }
            assertEquals(clientEnd.local, assertIs<StunResult.Done>(client.results.single()).mapped)
            clientHost.close(clientLoop.now())
            serverHost.close(rig.loop.now())
            clientLoop.close()
            rig.loop.close()
        }

    @Test
    fun aParkBlocksForTheTimeThatIsLeftAndNotAtAllWhenNoneIs() =
        check {
            val time = TestTimeSource()
            val asked = ArrayList<Duration>()
            val real = (openLinkPoller() as PollerOpened.Opened).poller
            val poller =
                object : LinkPoller by real {
                    override fun block(atMost: Duration) {
                        asked += atMost
                    }
                }
            val loop = UdpIceNetwork(lazyOf(udpEngine(factory)), { PollerOpened.Opened(poller) }, blockingThreads, time).enter()
            time += 1.milliseconds
            loop.park(DatagramWake.at(Nanos(2_500_000)))
            time += 2.milliseconds
            loop.park(DatagramWake.at(Nanos(2_500_000)))
            loop.park(DatagramWake.Idle)
            assertEquals(listOf(1.5.milliseconds, Duration.INFINITE), asked)
            loop.close()
        }

    @Test
    fun aWaitIsRoundedUpToMillisecondsSoThatItDoesNotEndBeforeItsTime() {
        assertEquals(listOf(0L, 1L, 1L, 2L), listOf(0, 1, 1_000_000, 1_000_001).map { it.nanoseconds.wholeMillisUp() })
    }

    /** A link that is what [inner] is but for the way it is waited on. */
    private open class Dressed(
        private val inner: DatagramLink,
        override val waits: LinkWaits = inner.waits,
        override val roomWake: RoomWake = inner.roomWake,
        override val sendWait: SendWait = inner.sendWait,
    ) : DatagramLink by inner {
        var closes = 0
            private set

        override fun close(): LinkClosed {
            closes++
            return inner.close()
        }
    }

    private fun engineOf(dress: (DatagramLink) -> DatagramLink): DatagramEngine {
        val real = udpEngine(factory)
        return object : DatagramEngine {
            override fun open(spec: LinkSpec): Opened {
                val opened = real.open(spec) as? Opened.Link ?: error("loopback opens")
                return Opened.Link(dress(opened.link), opened.paths, opened.groups, opened.local, opened.granted)
            }
        }
    }

    /** The real engine opens both kinds; that it sets the bit is its own test's business. */
    @Test
    fun anEndIsOpenedWithTheFragmentationItIsAskedFor() =
        check {
            val asked = ArrayList<Fragmentation>()
            val real = udpEngine(factory)
            val rig =
                rig(
                    object : DatagramEngine {
                        override fun open(spec: LinkSpec): Opened {
                            asked += spec.fragmentation
                            return real.open(spec)
                        }
                    },
                )
            for (kind in EndFragmentation.entries) assertIs<EndOpened.Opened>(rig.loop.open(loopback, kind))
            assertEquals(listOf(Fragmentation.Allowed, Fragmentation.DontFragment), asked)
            rig.loop.close()
        }

    @Test
    fun aLinkWithoutRoomIsWaitedOnUntilItHasSome() =
        check {
            val rig = rig(engineOf { Dressed(it, roomWake = RoomWake.Signalled, sendWait = SendWait.SocketFull) })
            assertIs<EndOpened.Opened>(rig.loop.open(loopback, EndFragmentation.Allowed))
            rig.loop.park(DatagramWake.Idle) // the socket underneath has room, and nothing to read
            assertEquals(1, rig.poller.ended)
            rig.loop.close()
        }

    @Test
    fun aLinkThatCallsBackAtTheMomentTheLoopBlocksEndsTheBlock() =
        check {
            val news = LoopWake()
            val rig = rig(engineOf { Dressed(it, waits = LinkWaits.Callbacks(news)) }) { news.fire() }
            assertIs<EndOpened.Opened>(rig.loop.open(loopback, EndFragmentation.Allowed))
            rig.loop.park(DatagramWake.Idle)
            assertEquals(1, rig.poller.ended)
            rig.loop.close()
        }

    @Test
    fun aLinkWaitedOnInAWayThisPlatformHasNotIsClosedAndRefused() =
        check {
            val opened = ArrayList<Dressed>()
            val rig = rig(engineOf { link -> Dressed(link, waits = LinkWaits.Completions).also { opened += it } })
            val refused = assertIs<EndOpened.Refused>(rig.loop.open(loopback, EndFragmentation.Allowed))
            assertEquals(DatagramRefusal.LinkRefusal.Broken.Unsupported, refused.why)
            assertEquals(1, opened.single().closes)
            rig.loop.close()
        }

    @Test
    fun aTakenPortIsRefusedWithItsReasonAndTheLoopGoesOn() =
        check {
            val rig = rig()
            val first = rig.loop.open(loopback, EndFragmentation.Allowed) as EndOpened.Opened
            assertEquals(
                DatagramRefusal.Address.InUse,
                assertIs<EndOpened.Refused>(rig.loop.open(first.local, EndFragmentation.Allowed)).why,
            )
            assertIs<EndOpened.Opened>(rig.loop.open(loopback, EndFragmentation.Allowed))
            rig.loop.close()
        }

    @Test
    fun anAddressThisHostDoesNotHaveIsRefusedWithItsReason() =
        check {
            val rig = rig()
            val elsewhere = TransportAddress(IpAddress.V4(0xC0000201u), 0u) // 192.0.2.1, documentation only (RFC 5737)
            assertEquals(
                DatagramRefusal.Address.Unavailable,
                assertIs<EndOpened.Refused>(rig.loop.open(elsewhere, EndFragmentation.Allowed)).why,
            )
            rig.loop.close()
        }

    @Test
    fun aHostWithoutAnythingToWaitWithRefusesEveryEndAndCanStillBeWoken() =
        check {
            val network =
                UdpIceNetwork(
                    lazyOf(udpEngine(factory)),
                    { PollerOpened.Refused(DatagramRefusal.Descriptors.Process) },
                    blockingThreads,
                    TimeSource.Monotonic,
                )
            val loop = network.enter()
            assertEquals(
                DatagramRefusal.Descriptors.Process,
                assertIs<EndOpened.Refused>(loop.open(loopback, EndFragmentation.Allowed)).why,
            )
            loop.wake()
            loop.park(DatagramWake.Idle)
            loop.close()
        }

    /** The I/O pool gives the application 64 threads. Waiting loops take none of them. */
    @Test
    fun moreWaitingLoopsThanTheIoPoolHasThreadsLeaveItToTheApplication() =
        check {
            val blocking = List(IO_POOL + 1) { CompletableDeferred<Unit>() }
            val rigs = blocking.map { entered -> rig { entered.complete(Unit) } }
            val parked = rigs.map { launch { it.loop.park(DatagramWake.Idle) } }
            for (entered in blocking) entered.await()
            assertEquals("ran", withContext(Dispatchers.IO) { "ran" })
            for (rig in rigs) rig.loop.wake()
            for (park in parked) park.join()
            assertEquals(rigs.size, rigs.sumOf { it.poller.ended })
            for (rig in rigs) rig.loop.close()
        }

    @Test
    fun whatASignalUsesIsReleasedAfterTheLastSignalAndOnce() {
        val heard = ArrayList<String>()
        lateinit var gate: WakeGate
        gate =
            WakeGate(
                object : Wakeable {
                    override fun signal() {
                        gate.close() // the loop ends while this thread is about to signal
                        heard += "signalled"
                    }

                    override fun release() {
                        heard += "released"
                    }
                },
            )
        assertEquals(true, gate.arm())
        gate.wake()
        gate.wake()
        assertEquals(listOf("signalled", "released"), heard)
    }

    private companion object {
        const val IO_POOL = 64
        val WATCHDOG = 60.seconds
    }
}

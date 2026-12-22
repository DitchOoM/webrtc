@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.CountingBufferFactory
import com.ditchoom.datagramsim.LeakTrackingFactory
import com.ditchoom.datagramsim.MS
import com.ditchoom.datagramsim.run
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.ReflexiveAnswer
import com.ditchoom.webrtc.ice.ReflexiveMachine
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.toPeerKey
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The buffer factory is injectable and the session is steady: the agent allocates in proportion to the messages it sends and never per
 * timer tick, and everything it allocated comes back. A tracker given to the agents (not to the net, whose copies come from the same
 * seam) would see a leak in production code only.
 */
class IceBufferLifecycleOverVirtualNetTest : IceWorlds() {
    private val consentCycles = 10
    private val perCycleBound = 40

    private fun World.connect() = assertTrue(run { bothConnected() }, "alice ${alice.machine.state} bob ${bob.machine.state}")

    private fun live(w: World) =
        w.alice.machine.state
            .let { it is IceConnectionState.Connected || it is IceConnectionState.Completed }

    @Test
    fun theInjectedBufferFactoryIsUsedForTheAgentsDatagrams() {
        val counting = CountingBufferFactory(BufferFactory.Default)
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)), config = IceConfig(bufferFactory = counting))
        w.connect()
        assertTrue(counting.allocations > 0, "a hardwired default factory somewhere on the datagram path would leave this at zero")
    }

    /**
     * The old bound (40 allocations per consent cycle, counted at a factory the net shared with both agents) is kept. RED today, and a
     * finding: the growth is proportional to the messages and not to time (measured: 10 cycles of 1 s, 10 of 4 s over four times the time,
     * and 5 of 8 s give 480, 480 and 240 allocations), so there is no per-tick leak; but it is 48 per cycle for the two agents' own
     * allocations alone, 12 per datagram sent.
     */
    @Test
    fun allocationsStayBoundedAcrossConsentCyclesWithNoPerTickLeak() {
        val counting = CountingBufferFactory(BufferFactory.Default)
        val config = IceConfig(bufferFactory = counting, consentInterval = 1.seconds, consentTimeout = 1000.seconds)
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)), config = config)
        w.connect()
        val afterConnect = counting.allocations
        w.runFor((consentCycles + 1) * 1_000L)
        val growth = counting.allocations - afterConnect
        assertTrue(growth > 0, "consent refreshes keep flowing ($growth)")
        assertTrue(growth < consentCycles * perCycleBound, "allocations grow with messages, not ticks ($growth over $consentCycles cycles)")
        assertTrue(live(w), "still connected: the bound is not met by the session dying")
    }

    @Test
    fun buffersComeBackWhenTheSessionThatAllocatedThemIsDone() {
        val tracker = LeakTrackingFactory()
        val config = IceConfig(bufferFactory = tracker, consentInterval = 1.seconds, consentTimeout = 1000.seconds)
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)), config = config)
        w.connect()
        w.runFor((consentCycles + 1) * 1_000L)
        assertTrue(live(w), "still connected: the count below is a live session's, not a dead one's")
        tracker.assertNoLeaks("an ICE session over $consentCycles consent cycles")
    }

    private fun reflexiveAnswer(
        silent: Boolean,
        tracker: LeakTrackingFactory,
    ): ReflexiveAnswer {
        val net = VirtualDatagramNet(factory)
        val client = v4(0, 1, 4000)
        val server = v4(0, 90, 3478)
        val upper = com.ditchoom.datagramsim.PayloadPeer(client.toPeerKey(), server.toPeerKey())
        val reflexive = ReflexiveMachine(upper, tracker)
        val clientHost = DatagramHost(reflexive, factory)
        clientHost.add(client.toPeerKey(), net.link(client.toPeerKey()))
        val hosts = arrayListOf(clientHost)
        if (!silent) {
            val serverHost = DatagramHost(StunServerMachine(), factory)
            serverHost.add(server.toPeerKey(), net.link(server.toPeerKey()))
            hosts += serverHost
        }
        reflexive.ask(client.toPeerKey(), server.toPeerKey())
        assertTrue(net.run(hosts, limit = Nanos(300_000 * MS)) { reflexive.hasAnswers }, "the question ended")
        lateinit var answer: ReflexiveAnswer
        reflexive.drain { answer = it }
        return answer
    }

    @Test
    fun aServerReflexiveQuestionReturnsItsRequestBuffer() {
        val tracker = LeakTrackingFactory()
        assertIs<ReflexiveAnswer.Mapped>(reflexiveAnswer(silent = false, tracker = tracker), "the STUN server answered")
        tracker.assertNoLeaks("a server-reflexive question that was answered")
    }

    @Test
    fun aServerReflexiveQuestionReturnsItsRequestBufferWhenTheServerNeverAnswers() {
        // A silent server costs several sends of the one request, and the release has to happen exactly once however many there were.
        val tracker = LeakTrackingFactory()
        assertIs<ReflexiveAnswer.Missing>(reflexiveAnswer(silent = true, tracker = tracker), "no server, no srflx")
        tracker.assertNoLeaks("a server-reflexive question that timed out after several retransmissions")
    }

    @Test
    fun antiVacuityTheTrackerCatchesABufferThatIsNeverReleased() {
        // Without this a green assertNoLeaks above could mean "nothing leaks" or "the probe cannot see a leak at all".
        val tracker = LeakTrackingFactory()
        val config = IceConfig(bufferFactory = tracker, consentInterval = 1.seconds, consentTimeout = 1000.seconds)
        val w = world(listOf(v4(0, 1, 4000)), listOf(v4(0, 2, 5000)), config = config)
        w.connect()
        tracker.allocate(64.bytes, ByteOrder.BIG_ENDIAN) // deliberately never released
        assertFailsWith<AssertionError>("a buffer that never came back must be reported") {
            tracker.assertNoLeaks("a session with one deliberately leaked buffer")
        }
    }
}

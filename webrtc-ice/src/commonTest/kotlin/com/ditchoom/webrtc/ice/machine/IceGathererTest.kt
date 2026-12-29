package com.ditchoom.webrtc.ice.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.TurnServerMachine
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.DatagramOutbox
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.webrtc.ice.CandidateOffer
import com.ditchoom.webrtc.ice.DataCarrier
import com.ditchoom.webrtc.ice.DatagramLoop
import com.ditchoom.webrtc.ice.Driven
import com.ditchoom.webrtc.ice.EndFragmentation
import com.ditchoom.webrtc.ice.EndOpened
import com.ditchoom.webrtc.ice.FoundServer
import com.ditchoom.webrtc.ice.GatherPlan
import com.ditchoom.webrtc.ice.GatheredCandidate
import com.ditchoom.webrtc.ice.GatheringSink
import com.ditchoom.webrtc.ice.IceAgent
import com.ditchoom.webrtc.ice.IceCandidate
import com.ditchoom.webrtc.ice.IceConfig
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceFailureReason
import com.ditchoom.webrtc.ice.IceGatherer
import com.ditchoom.webrtc.ice.IceGatheringNotice
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.IcePath
import com.ditchoom.webrtc.ice.IceRole
import com.ditchoom.webrtc.ice.LaterServers
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.LoopCommand
import com.ditchoom.webrtc.ice.LoopEnding
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.NewAddresses
import com.ditchoom.webrtc.ice.ReflexiveFailure
import com.ditchoom.webrtc.ice.SecondOn
import com.ditchoom.webrtc.ice.SecondRoute
import com.ditchoom.webrtc.ice.TurnFailure
import com.ditchoom.webrtc.ice.TurnPermissionRefusal
import com.ditchoom.webrtc.ice.TurnServer
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.ice.driveDatagrams
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.StunServerMachine
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Gathering through [IceGatherer], hosted by the production loop on the virtual network and the test scheduler's clock. */
class IceGathererTest {
    private val factory = BufferFactory.Default
    private val upperA = PeerKey.v4(9, 0xC0000201L)
    private val upperB = PeerKey.v4(9, 0xC0000202L)

    private fun v4(
        d: Int,
        port: Int,
    ) = TransportAddress(IpAddress.V4(((10 shl 24) or d).toUInt()), port.toUShort())

    private val stunServer = v4(90, 3478)
    private val turnServer = v4(91, 3478)
    private val relayEnds = listOf(v4(91, 50_000), v4(91, 50_001))

    private inner class Side(
        test: TestScope,
        val network: VirtualIceNetwork,
        role: IceRole,
        seed: Int,
        local: PeerKey,
        remote: PeerKey,
        scope: CoroutineScope = test.backgroundScope,
        second: SecondRoute = SecondRoute.None,
    ) : GatheringSink {
        val gathered = ArrayList<GatheredCandidate>()
        val notices = ArrayList<IceGatheringNotice>()
        val upper = PayloadPeer(local, remote)
        val ice = IceMachine(IceAgent(role, Random(seed), IceConfig(bufferFactory = factory)), upper, local, remote)
        private val port = network.enter()
        val gatherer = IceGatherer(port, ice, factory, this, EndFragmentation.Allowed, secondRoute = second)
        val loop: DatagramLoop =
            driveDatagrams(scope, port, factory) {
                Driven(
                    gatherer,
                    object : LoopEnding {
                        override val budget: Duration = 2.seconds

                        override fun begin(now: com.ditchoom.sansio.Nanos) = gatherer.beginClose()

                        override fun isOver() = gatherer.isOver

                        override fun release() = gatherer.release()
                    },
                )
            }

        override fun onGathered(gathered: GatheredCandidate) {
            this.gathered += gathered
        }

        override fun onRelayRefusal(refusal: TurnPermissionRefusal) = Unit

        val complete = ArrayList<Ufrag>()

        override fun onGathered(ufrag: Ufrag) {
            complete += ufrag
        }

        override fun onNotice(notice: IceGatheringNotice) {
            notices += notice
        }

        val tooLate = ArrayList<IpAddress>()

        override fun onOpensTooLate(address: IpAddress) {
            tooLate += address
        }

        override fun later(command: LoopCommand) = loop.post(command)

        fun gather(
            plan: GatherPlan,
            preferred: Set<IpAddress> = emptySet(),
        ) = loop.post(LoopCommand { host, _ -> gatherer.gather(plan, gatherer.round, host, preferred) })

        fun finds(server: FoundServer) =
            loop.post(LoopCommand { host, _ -> gatherer.gatherFrom(server, CandidateOffer.All, gatherer.round, host) })

        fun sends(number: Int) = loop.post(LoopCommand { _, _ -> upper.send(byteArrayOf(0x16, number.toByte())) })

        fun has(vararg addresses: TransportAddress) =
            loop.post(
                LoopCommand {
                    host,
                    now,
                    ->
                    gatherer.hostHas(addresses.map { LocalInterface(NetworkId("net${it.ip}"), it) }, host, now)
                },
            )

        fun restart() = loop.post(LoopCommand { host, now -> gatherer.restart(host, now) })
    }

    private fun TestScope.network() = VirtualIceNetwork(factory) { currentTime * 1_000_000 }

    private fun turn(vararg plan: TransportAddress) =
        GatherPlan(plan.toList(), turnServers = listOf(TurnServer(turnServer, "alice", "secret")))

    private fun TestScope.serveTurn(network: VirtualIceNetwork): TurnServerMachine {
        val server = TurnServerMachine(turnServer.toPeerKey(), relayEnds.map { it.toPeerKey() }, factory, mapOf("alice" to "secret"))
        network.serve(backgroundScope, server, factory, turnServer, *relayEnds.toTypedArray())
        return server
    }

    /** Credentials and every candidate gathered so far, as signalling carries them. */
    private fun signal(
        a: Side,
        b: Side,
    ) {
        a.loop.post(LoopCommand { _, _ -> a.ice.setRemoteCredentials(b.ice.localCredentials) })
        b.loop.post(LoopCommand { _, _ -> b.ice.setRemoteCredentials(a.ice.localCredentials) })
        for (g in b.gathered) {
            if (g.ufrag ==
                b.ice.localCredentials.ufrag
            ) {
                a.loop.post(LoopCommand { _, _ -> a.ice.addRemoteCandidate(g.candidate) })
            }
        }
        for (g in a.gathered) {
            if (g.ufrag ==
                a.ice.localCredentials.ufrag
            ) {
                b.loop.post(LoopCommand { _, _ -> b.ice.addRemoteCandidate(g.candidate) })
            }
        }
    }

    @Test
    fun aHostEndOnPortZeroAdvertisesThePortTheSystemChose() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 0))))
            delay(1)
            val host = assertIs<IceCandidate.Host>(a.gathered.single().candidate)
            assertEquals(network.openEnds.single(), host.address)
            assertTrue(host.address.port.toInt() != 0)
        }

    @Test
    fun aTranslatedEndGetsAServerReflexiveCandidateOnItsHostBase() =
        runTest {
            val network = network()
            network.serve(backgroundScope, StunServerMachine(), factory, stunServer)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), listOf(stunServer)))
            // The end exists after the loop's first turn; its first request is lost, so the second one goes out through the translation.
            network.net.dropRule = VirtualDatagramNet.DropRule { _, _, index -> index == 0 }
            delay(1)
            network.net.rebind(v4(1, 4000).toPeerKey(), v4(200, 61_000).toPeerKey())
            delay(5_000)
            val reflexive =
                a.gathered
                    .map { it.candidate }
                    .filterIsInstance<IceCandidate.ServerReflexive>()
                    .single()
            assertEquals(v4(200, 61_000), reflexive.address)
            assertEquals(v4(1, 4000), reflexive.base)
        }

    @Test
    fun aServerOfEachFamilyIsAskedAndASilentOneIsNotWaitedForWhenAnotherHasAnswered() =
        runTest {
            fun v6(
                d: Int,
                port: Int,
            ) = TransportAddress(IpAddress.V6(0x20010DB8_00000000uL, d.toULong()), port.toUShort())
            val network = network()
            val silent = v4(92, 3478)
            network.serve(backgroundScope, PayloadPeer(upperA, upperB), factory, silent)
            network.serve(backgroundScope, StunServerMachine(), factory, stunServer)
            network.serve(backgroundScope, StunServerMachine(), factory, v6(90, 3478))
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000), v6(1, 4000)), listOf(silent, stunServer, v6(90, 3478))))
            network.net.dropRule = VirtualDatagramNet.DropRule { _, _, index -> index < 3 }
            delay(1)
            network.net.rebind(v4(1, 4000).toPeerKey(), v4(200, 61_000).toPeerKey())
            network.net.rebind(v6(1, 4000).toPeerKey(), v6(200, 61_000).toPeerKey())
            delay(5_000)
            val reflexive = a.gathered.map { it.candidate }.filterIsInstance<IceCandidate.ServerReflexive>()
            assertEquals(setOf(v4(200, 61_000), v6(200, 61_000)), reflexive.map { it.address }.toSet())
            assertEquals(1, a.complete.size, "everything that can be learned is known")
            assertTrue(a.notices.isEmpty(), "no candidate is missing: ${a.notices}")
        }

    /** Two ends and three servers: a burst of six is six mappings in a router at once. */
    @Test
    fun questionsToStunServersBeginApartAndEveryEndHasItsFirstBeforeAnyHasItsSecond() =
        runTest {
            val network = network()
            val servers = listOf(v4(90, 3478), v4(92, 3478), v4(93, 3478))
            for (server in servers) network.serve(backgroundScope, PayloadPeer(upperA, upperB), factory, server)
            val asked = ArrayList<Triple<Long, TransportAddress, TransportAddress>>()
            network.net.dropRule =
                VirtualDatagramNet.DropRule { from, to, _ ->
                    asked += Triple(currentTime, from.toTransportAddress(), to.toTransportAddress())
                    true
                }
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000), v4(2, 4000)), servers))
            delay(400)
            assertEquals(List(6) { it * 20L }, asked.map { it.first })
            assertEquals(List(6) { v4(1 + it % 2, 4000) }, asked.map { it.second })
            assertEquals(servers.flatMap { listOf(it, it) }, asked.map { it.third })
        }

    /** The host's candidate goes out at once. The end of candidates waits for the last server, and one that is found after that is not asked. */
    @Test
    fun aServerFoundLaterIsAskedFromTheEndsThatAreOpen() =
        runTest {
            val network = network()
            network.serve(backgroundScope, StunServerMachine(), factory, stunServer)
            serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), later = LaterServers.LookedUp { }))
            delay(30_000)
            assertIs<IceCandidate.Host>(a.gathered.single().candidate)
            assertTrue(a.complete.isEmpty())
            a.finds(FoundServer.Stun(stunServer))
            a.finds(FoundServer.Turn(TurnServer(turnServer, "alice", "secret")))
            a.loop.post(LoopCommand { _, _ -> a.gatherer.gatherNoMore(a.gatherer.round) })
            delay(5_000)
            assertEquals(1, a.gathered.count { it.candidate is IceCandidate.Relayed }, "${a.gathered}")
            assertEquals(1, a.complete.size)
            val open = network.openEnds.size
            a.finds(FoundServer.Turn(TurnServer(turnServer, "alice", "secret")))
            delay(5_000)
            assertEquals(open, network.openEnds.size)
        }

    @Test
    fun anUntranslatedEndGetsNoSecondCandidateForTheSameAddress() =
        runTest {
            val network = network()
            network.serve(backgroundScope, StunServerMachine(), factory, stunServer)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), listOf(stunServer)))
            delay(5_000)
            assertIs<IceCandidate.Host>(a.gathered.single().candidate)
            assertTrue(a.notices.isEmpty())
        }

    @Test
    fun aSilentServerAndAnUnusableAddressAreNoticesAndTheOtherCandidatesStand() =
        runTest {
            val network = network()
            network.refuses = { it == v4(2, 4000) }
            network.serve(backgroundScope, PayloadPeer(upperA, upperB), factory, stunServer) // takes requests, answers none
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(2, 4000), v4(1, 4000)), listOf(stunServer)))
            delay(60_000)
            assertEquals(
                v4(1, 4000),
                a.gathered
                    .single()
                    .candidate.address,
            )
            assertEquals(v4(2, 4000), assertIs<IceGatheringNotice.AddressUnusable>(a.notices[0]).address)
            assertEquals(ReflexiveFailure.NoResponse, assertIs<IceGatheringNotice.ReflexiveUnavailable>(a.notices[1]).why)
        }

    @Test
    fun aRelayTheServerRefusesForItsQuotaIsANoticeAndTheHostCandidateStandsAndNoRelayIsOffered() =
        runTest {
            val network = network()
            val server =
                TurnServerMachine(
                    turnServer.toPeerKey(),
                    relayEnds.map { it.toPeerKey() },
                    factory,
                    mapOf("alice" to "secret"),
                    quota = TurnServerMachine.AllocationQuota.PerUser(1),
                )
            network.serve(backgroundScope, server, factory, turnServer, *relayEnds.toTypedArray())
            val incumbent = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            incumbent.gather(turn(v4(1, 4000)))
            delay(5_000)
            assertEquals(1, server.live, "the user's only allocation is spent")

            val refused = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            refused.gather(turn(v4(2, 5000)))
            delay(5_000)

            assertIs<IceCandidate.Host>(refused.gathered.single().candidate, "a refused relay is not a failed gather")
            val notice = assertIs<IceGatheringNotice.RelayUnavailable>(refused.notices.single())
            assertEquals(486, assertIs<TurnFailure.Rejected>(notice.why).error.code)
            assertEquals(1, server.quotaRefusals)
        }

    @Test
    fun aRelayIsGatheredOnAnEndOfItsOwnAndHandedBackWhenTheScopeIsCancelled() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            val job = Job(coroutineContext.job)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB, CoroutineScope(coroutineContext + job))
            a.gather(turn(v4(1, 4000)))
            delay(5_000)
            val relay =
                a.gathered
                    .map { it.candidate }
                    .filterIsInstance<IceCandidate.Relayed>()
                    .single()
            assertTrue(relay.address in relayEnds)
            assertTrue(relay.relatedAddress != v4(1, 4000), "the relay has an end of its own")
            assertEquals(1, server.live)
            job.cancelAndJoin()
            assertEquals(0, server.live, "a cancelled scope still gives the allocation back")
            assertTrue(network.openEnds.none { it.ip == v4(1, 0).ip }, "and closes its ends: ${network.openEnds}")
        }

    /** Not just dropped: a server keeps an allocation for ten minutes, and a user's quota with it (RFC 8656 section 7). */
    @Test
    fun aRelayNobodyUsesIsHandedBackWhenThePairHasSettled() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(turn(v4(1, 4000)))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1_000)
            assertEquals(1, server.live)
            signal(a, b)
            delay(2_000)
            assertEquals(1, server.live)
            delay(10_000)
            assertEquals(0, server.live)
            assertEquals(setOf(v4(1, 4000)), network.openEnds.filter { it.ip == v4(1, 0).ip }.toSet())
            assertIs<IcePath.Nominated>(a.ice.path)
        }

    /** Nobody sends anything, so only the checks for consent notice that the way is dead. The second one takes its place all the same, on both sides. */
    @Test
    fun anIdleSessionGoesOverToItsSecondPairToo() =
        runTest {
            for (role in IceRole.entries) {
                val network = network()
                val a = Side(this, network, role, 1, upperA, upperB, second = SecondRoute.Ready)
                val b = Side(this, network, role.opposite, 2, upperB, upperA)
                a.gather(GatherPlan(listOf(v4(1, 4000), v4(3, 4001))), preferred = setOf(v4(1, 0).ip))
                a.has(v4(1, 0), v4(3, 0))
                b.gather(GatherPlan(listOf(v4(2, 5000))))
                delay(1)
                signal(a, b)
                delay(20_000)
                assertEquals(v4(1, 4000), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base)
                val dead = v4(1, 4000).toPeerKey()
                network.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from == dead || to == dead }
                delay(16_000)
                assertEquals(v4(3, 4001), assertIs<IcePath.Nominated>(a.ice.path, "$role").pair.local.base)
                assertEquals(v4(3, 4001), assertIs<IcePath.Nominated>(b.ice.path, "$role").pair.remote.address)
                a.loop.stop()
                b.loop.stop()
                delay(5_000)
            }
        }

    /** A VPN has come, and only its own addresses may be kept ready. The end on the other network is closed at once, and nothing is chosen in its place. */
    @Test
    fun aSecondPairThatMayNotBeKeptIsGivenUpAtOnce() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB, second = SecondRoute.Ready)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(GatherPlan(listOf(v4(1, 4000), v4(3, 4001), v4(4, 4002))), preferred = setOf(v4(1, 0).ip))
            a.has(v4(1, 0), v4(3, 0), v4(4, 0))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1)
            signal(a, b)
            delay(60_000)
            assertEquals(2, network.openEnds.count { it.ip != v4(2, 0).ip })
            a.loop.post(LoopCommand { _, _ -> a.gatherer.keepSecondOn(SecondOn.Only(setOf(v4(9, 0).ip))) })
            delay(100)
            assertEquals(listOf(v4(1, 4000)), network.openEnds.filter { it.ip != v4(2, 0).ip })
            delay(60_000)
            assertEquals(v4(1, 4000), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base)
        }

    /** A host with one address has no second way: its relay stands behind the same address, so it is handed back as soon as the pair has settled. */
    @Test
    fun aRelayBehindTheAddressInUseIsNoSecondPair() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB, second = SecondRoute.Ready)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(turn(v4(1, 4000)))
            a.has(v4(1, 0))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(100)
            assertEquals(1, server.live)
            signal(a, b)
            delay(20_000)
            assertEquals(v4(1, 4000), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base)
            assertEquals(0, server.live)
        }

    /** With a second network one end on it stays, though the first had the head start, and not the relays: what answers directly is kept. The rest is closed. */
    @Test
    fun aSecondPairOnTheOtherNetworkStaysOpenWhenThePairHasSettled() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB, second = SecondRoute.Ready)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(turn(v4(1, 4000), v4(3, 4001)), preferred = setOf(v4(1, 0).ip))
            a.has(v4(1, 0), v4(3, 0))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1_000)
            assertEquals(2, server.live)
            signal(a, b)
            delay(20_000)
            assertEquals(v4(1, 4000), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base)
            assertEquals(0, server.live)
            assertEquals(setOf(v4(1, 4000), v4(3, 4001)), network.openEnds.filter { it.ip == v4(1, 0).ip || it.ip == v4(3, 0).ip }.toSet())
            assertEquals(0, a.ice.takeOvers)
            a.loop.stop()
            b.loop.stop()
            delay(5_000)
            assertEquals(emptyList(), network.openEnds.filter { it.ip != turnServer.ip })
        }

    @Test
    fun aRestartKeepsTheOutgoingEndsUntilTheNewGenerationNominatesAndThenClosesThemAndTheirRelay() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(turn(v4(1, 4000)))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1_000)
            signal(a, b)
            delay(2_000) // it has not settled yet, so all it has is still open
            assertIs<IcePath.Nominated>(a.ice.path)

            a.restart()
            b.restart()
            a.gather(GatherPlan(listOf(v4(1, 4001))))
            b.gather(GatherPlan(listOf(v4(2, 5001))))
            delay(1_000)
            assertIs<IcePath.Restarting>(a.ice.path)
            assertTrue(v4(1, 4000) in network.openEnds, "data still rides the outgoing pair")
            assertEquals(1, server.live)
            assertTrue(a.gatherer.holds(v4(1, 4000)))

            signal(a, b)
            delay(1_000)
            b.sends(1)
            delay(4_000)
            assertEquals(v4(1, 4001), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base)
            assertEquals(setOf(v4(1, 4001)), network.openEnds.filter { it.ip == v4(1, 0).ip }.toSet())
            assertEquals(0, server.live, "the outgoing generation's relay went back to its server")
            assertTrue(!a.gatherer.holds(v4(1, 4000)))
        }

    @Test
    fun aRollbackClosesTheNewEndsAndAPlanMadeForThemOpensNothing() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(GatherPlan(listOf(v4(1, 4000))))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1)
            signal(a, b)
            delay(5_000)
            val pair = assertIs<IcePath.Nominated>(a.ice.path)
            val before = a.ice.localCredentials
            a.restart()
            a.gather(GatherPlan(listOf(v4(1, 4001))))
            delay(1)
            assertTrue(a.ice.localCredentials != before)
            val lateFor = a.gatherer.round
            a.loop.post(LoopCommand { host, now -> a.gatherer.rollback(host, now) })
            a.loop.post(LoopCommand { host, _ -> a.gatherer.gather(GatherPlan(listOf(v4(1, 4002))), lateFor, host) })
            delay(1)
            assertEquals(before, a.ice.localCredentials)
            assertEquals(pair, a.ice.path)
            assertEquals(setOf(v4(1, 4000), v4(2, 5000)), network.openEnds)
        }

    private val open = NewAddresses.GetAnEnd()

    /** What is still asked keeps the generation open; without a question the end of the candidates is told at once. */
    @Test
    fun anAddressThatComesGetsAnEndAndAsksTheServersOfThePlan() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), stunServers = listOf(stunServer), newAddresses = open))
            a.has(v4(1, 0))
            delay(1)
            assertTrue(a.gatherer.isOpen)
            a.has(v4(1, 0), v4(3, 0))
            network.serve(backgroundScope, StunServerMachine(), factory, stunServer)
            delay(1)
            assertFalse(a.gatherer.lacks())
            assertEquals(listOf(v4(1, 4000).ip, v4(3, 0).ip), a.gathered.map { it.candidate.address.ip })
            assertEquals(
                2,
                a.gathered
                    .map { it.candidate.priority }
                    .toSet()
                    .size,
            )
            network.net.rebind(
                a.gathered
                    .last()
                    .candidate.address
                    .toPeerKey(),
                v4(200, 61_000).toPeerKey(),
            )
            delay(5_000)
            assertEquals(
                v4(200, 61_000),
                a.gathered
                    .filter { it.candidate is IceCandidate.ServerReflexive }
                    .single()
                    .candidate.address,
            )
            delay(20_000)
            assertEquals(1, a.complete.size)
            assertFalse(a.gatherer.isOpen)
        }

    /** RFC 8838 section 13: nothing more is told after the end of the candidates, so the address waits for a restart and is in its plan. */
    @Test
    fun afterTheEndOfTheCandidatesAnAddressIsLackedUntilARestart() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), newAddresses = open))
            a.has(v4(1, 0))
            delay(1)
            assertEquals(1, a.complete.size)
            assertFalse(a.gatherer.lacks())
            a.has(v4(1, 0), v4(3, 0))
            delay(1)
            assertEquals(1, a.gathered.size)
            assertTrue(a.gatherer.lacks())
            assertEquals(setOf(v4(1, 4000)), network.openEnds)
            a.restart()
            delay(1)
            assertFalse(a.gatherer.lacks(), "the plan that is awaited names it")
            a.gather(GatherPlan(listOf(v4(1, 4001), v4(3, 4002)), newAddresses = open))
            delay(1)
            assertFalse(a.gatherer.lacks())
        }

    /** The same section: "in all cases" not after a nomination, however long a server still has to answer. */
    @Test
    fun afterANominationAnAddressIsLackedToo() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(GatherPlan(listOf(v4(1, 4000)), stunServers = listOf(stunServer), newAddresses = open))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            a.has(v4(1, 0))
            delay(1)
            signal(a, b)
            delay(1_000)
            assertIs<IcePath.Nominated>(a.ice.path)
            assertEquals(emptyList(), a.complete)
            a.has(v4(1, 0), v4(3, 0))
            delay(1)
            assertEquals(1, a.gathered.size)
            assertTrue(a.gatherer.lacks())
        }

    /** And no server-reflexive one either, when the server's answer comes after the nomination. */
    @Test
    fun whatAServerSaysAfterTheNominationIsNotTold() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(GatherPlan(listOf(v4(1, 4000)), stunServers = listOf(stunServer), newAddresses = open))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1)
            signal(a, b)
            delay(1_000)
            assertIs<IcePath.Nominated>(a.ice.path)
            network.net.rebind(v4(1, 4000).toPeerKey(), v4(200, 61_000).toPeerKey())
            network.serve(backgroundScope, StunServerMachine(), factory, stunServer)
            delay(20_000)
            assertEquals(1, a.complete.size, "the server has answered")
            assertIs<IceCandidate.Host>(a.gathered.single().candidate)
            assertEquals(emptyList(), a.notices)
        }

    /** Nor a relayed one, when the relay is given that late. */
    @Test
    fun aRelayThatIsGivenAfterTheNominationIsNotTold() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB, second = SecondRoute.Ready)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            a.gather(turn(v4(1, 4000)))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1)
            signal(a, b)
            delay(1_000)
            assertIs<IcePath.Nominated>(a.ice.path)
            assertEquals(emptyList(), a.complete)
            val server = serveTurn(network)
            delay(2_000) // and before what is not needed is closed
            assertEquals(1, server.live)
            assertIs<IceCandidate.Host>(a.gathered.single().candidate)
            assertEquals(1, a.complete.size)
        }

    /** A server whose name was looked up is one of the plan's for an address that comes after that. */
    @Test
    fun anAddressThatComesAsksAServerThatWasFoundLater() =
        runTest {
            val network = network()
            val server = StunServerMachine()
            network.serve(backgroundScope, server, factory, stunServer)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), later = LaterServers.LookedUp { }, newAddresses = open))
            a.has(v4(1, 0))
            a.finds(FoundServer.Stun(stunServer))
            delay(5_000)
            assertEquals(1, server.served)
            a.has(v4(1, 0), v4(3, 0))
            delay(5_000)
            assertEquals(2, server.served)
        }

    /** On no network a restart's gathering has not begun; the first one that comes is told in it. */
    @Test
    fun aRestartOnNoNetworkTellsNoEndOfItsCandidates() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.loop.post(LoopCommand { _, _ -> a.gatherer.watchBegins() })
            a.restart()
            a.gather(GatherPlan(emptyList(), newAddresses = open))
            delay(1_000)
            a.has()
            delay(1_000)
            assertEquals(emptyList(), a.complete)
            a.has(v4(1, 0))
            delay(1)
            assertEquals(1, a.gathered.size)
            assertEquals(1, a.complete.size)
        }

    /** The plan is still made when the address comes: it is in it or not, and gets one end in either case. */
    @Test
    fun anAddressThatComesBeforeThePlanGetsOneEnd() =
        runTest {
            for (named in listOf(true, false)) {
                val network = network()
                val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
                a.has(v4(1, 0), v4(3, 0))
                delay(1)
                assertEquals(emptySet(), network.openEnds)
                a.gather(GatherPlan(if (named) listOf(v4(1, 0), v4(3, 0)) else listOf(v4(1, 0)), newAddresses = open))
                delay(1)
                assertEquals(setOf(v4(1, 0).ip, v4(3, 0).ip), network.openEnds.map { it.ip }.toSet())
                assertEquals(2, network.openEnds.size)
            }
        }

    /** Its candidate cannot be taken back (there is no word for that), and nothing is sent from it any more. The last end stays. */
    @Test
    fun anAddressThatGoesTakesItsEndAndItsRelayWithIt() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(turn(v4(1, 4000), v4(3, 4001)))
            a.has(v4(1, 0), v4(3, 0))
            delay(1_000)
            assertEquals(2, server.live)
            assertEquals(4, network.openEnds.count { it.ip != turnServer.ip })
            a.has(v4(1, 0))
            delay(1_000)
            assertEquals(1, server.live, "the relay was handed back")
            assertEquals(
                listOf(v4(1, 0).ip),
                network.openEnds
                    .map { it.ip }
                    .filter { it != turnServer.ip }
                    .distinct(),
            )
            a.has()
            delay(1_000)
            assertEquals(1, server.live)
            assertTrue(v4(1, 4000) in network.openEnds)
        }

    /** An application's own monitor may know of fewer addresses than the plan has. What it never named has not gone. */
    @Test
    fun anAddressTheMonitorNeverNamedKeepsItsEnd() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000), v4(3, 4001)), stunServers = listOf(stunServer), newAddresses = open))
            a.has(v4(1, 0))
            delay(1)
            assertEquals(setOf(v4(1, 4000), v4(3, 4001)), network.openEnds)
            a.has(v4(1, 0), v4(5, 0))
            delay(1)
            assertEquals(setOf(v4(1, 0).ip, v4(3, 0).ip, v4(5, 0).ip), network.openEnds.map { it.ip }.toSet())
        }

    @Test
    fun aGenerationTakesNoMoreThanSoManyNewAddresses() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), stunServers = listOf(stunServer), newAddresses = open))
            for (n in 10..60) {
                a.has(v4(1, 0), v4(n, 0))
                delay(1)
                assertTrue(network.openEnds.size <= 2)
            }
            assertEquals(1 + 16, a.gathered.size)
            assertTrue(a.gatherer.lacks())
        }

    /** Only the relay's candidate is told, also for an address that comes. */
    @Test
    fun aNewAddressIsNotToldWhereOnlyRelaysAre() =
        runTest {
            val network = network()
            serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val silent = TurnServer(v4(92, 3478), "alice", "secret")
            val plan = turn(v4(1, 0))
            a.gather(
                GatherPlan(plan.hosts, turnServers = plan.turnServers + silent, offer = CandidateOffer.RelayedOnly, newAddresses = open),
            )
            a.has(v4(1, 0))
            delay(1_000)
            a.has(v4(1, 0), v4(3, 0))
            delay(1_000)
            assertEquals(relayEnds.toSet(), a.gathered.map { it.candidate.address }.toSet())
        }

    @Test
    fun aPolicyThatWantsNoNewAddressesOrNotThisOneGetsNone() =
        runTest {
            for (how in listOf(NewAddresses.NotUsed, NewAddresses.GetAnEnd { it != v4(3, 0).ip })) {
                val network = network()
                val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
                a.gather(GatherPlan(listOf(v4(1, 4000)), stunServers = listOf(stunServer), newAddresses = how))
                a.has(v4(1, 0))
                a.has(v4(1, 0), v4(3, 0))
                delay(1)
                assertEquals(setOf(v4(1, 4000)), network.openEnds)
                assertFalse(a.gatherer.lacks())
            }
        }

    /** The system lists an IPv6 address one to two seconds before it lets anybody use it (RFC 4862 section 5.4). */
    @Test
    fun anAddressThatOpensOnlyLaterIsToldInTheSameGeneration() =
        runTest {
            for (planned in listOf(true, false)) {
                val network = network()
                val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
                val begins = currentTime
                network.refuses = { it.ip == v4(3, 0).ip && currentTime < begins + 1_790 }
                val hosts = if (planned) listOf(v4(1, 4000), v4(3, 0)) else listOf(v4(1, 4000))
                a.gather(GatherPlan(hosts, stunServers = listOf(stunServer), newAddresses = open))
                a.has(v4(1, 0), v4(3, 0))
                delay(1_700)
                assertEquals(1, a.gathered.size)
                assertEquals(emptyList(), a.complete)
                delay(600)
                assertEquals(listOf(v4(1, 0).ip, v4(3, 0).ip), a.gathered.map { it.candidate.address.ip })
                delay(60_000)
                assertEquals(1, a.complete.size)
                assertTrue(a.notices.none { it is IceGatheringNotice.AddressUnusable }, "${a.notices}")
                assertEquals(2, network.openEnds.size)
                assertEquals(emptyList(), a.tooLate)
            }
        }

    /** Nothing opens at all: ICE is told that no end is left when the tries are over, and the application once. */
    @Test
    fun anAddressThatNeverOpensIsTriedForFiveSecondsAndToldOnce() =
        runTest {
            val network = network()
            val tried = ArrayList<Long>()
            network.refuses = { tried.add(currentTime) }
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000))))
            delay(4_999)
            assertEquals(emptyList(), a.notices)
            assertEquals(emptyList(), a.complete)
            delay(60_000)
            assertEquals(List(11) { it * 500L }, tried)
            assertIs<IceGatheringNotice.AddressUnusable>(a.notices.single())
            assertEquals(1, a.complete.size)
            assertIs<IceConnectionState.Failed>(a.ice.state)
        }

    /** What time does not change is told at once and tried once. */
    @Test
    fun aPortThatIsTakenIsNotTriedAgain() =
        runTest {
            val network = network()
            val b = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            b.gather(GatherPlan(listOf(v4(1, 4000))))
            delay(1)
            var tried = 0
            network.refuses = {
                tried++
                false
            }
            val a = Side(this, network, IceRole.Controlling, 2, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000), v4(3, 0))))
            delay(1)
            assertIs<IceGatheringNotice.AddressUnusable>(a.notices.single())
            assertEquals(1, a.complete.size)
            delay(60_000)
            assertEquals(2, tried)
        }

    @Test
    fun anAddressThatGoesBeforeItOpensIsNotTriedAgain() =
        runTest {
            val network = network()
            var tried = 0
            network.refuses = { it.ip == v4(3, 0).ip && ++tried > 0 }
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            a.gather(GatherPlan(listOf(v4(1, 4000)), newAddresses = open, stunServers = listOf(stunServer)))
            a.has(v4(1, 0), v4(3, 0))
            delay(600)
            assertEquals(2, tried)
            a.has(v4(1, 0))
            delay(60_000)
            assertEquals(2, tried)
        }

    /** Where only relays are told, the relay's own end is what does not open. Each server is asked once in the end, also one that is found meanwhile. */
    @Test
    fun aRelayWaitsForItsAddressToo() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            network.refuses = { it.ip == v4(1, 0).ip && currentTime < 1_200 }
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val silent = TurnServer(v4(92, 3478), "alice", "secret")
            a.gather(
                GatherPlan(
                    listOf(v4(1, 0)),
                    turnServers = listOf(silent),
                    offer = CandidateOffer.RelayedOnly,
                    later = LaterServers.LookedUp { },
                ),
            )
            delay(600)
            a.finds(FoundServer.Turn(TurnServer(turnServer, "alice", "secret")))
            a.loop.post(LoopCommand { _, _ -> a.gatherer.gatherNoMore(a.gatherer.round) })
            delay(10_000)
            assertEquals(1, server.live)
            assertIs<IceCandidate.Relayed>(a.gathered.single().candidate)
            assertEquals(2, network.openEnds.count { it.ip == v4(1, 0).ip }, "one end for each server")
        }

    /** A pair is nominated before it opens, and the peer can be told nothing more in this generation: a restart would bring it, and not before. */
    @Test
    fun anAddressThatOpensAfterTheNominationIsLacked() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            network.refuses = { it.ip == v4(3, 0).ip && currentTime < 1_790 }
            a.gather(GatherPlan(listOf(v4(1, 4000), v4(3, 0)), newAddresses = open))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            a.has(v4(1, 0), v4(3, 0))
            delay(1)
            signal(a, b)
            delay(1_700)
            assertIs<IcePath.Nominated>(a.ice.path)
            assertFalse(a.gatherer.lacks(), "a restart now would not bring it")
            delay(60_000)
            assertEquals(listOf(v4(3, 0).ip), a.tooLate)
            assertTrue(a.gatherer.lacks())
            assertEquals(1, a.gathered.size)
            assertTrue(network.openEnds.none { it.ip == v4(3, 0).ip }, "the socket it was tried with is closed")
        }

    private suspend fun TestScope.connected(network: VirtualIceNetwork): Pair<Side, Side> {
        val a = Side(this, network, IceRole.Controlled, 1, upperA, upperB)
        val b = Side(this, network, IceRole.Controlling, 2, upperB, upperA)
        a.gather(GatherPlan(listOf(v4(1, 4000))))
        b.gather(GatherPlan(listOf(v4(2, 5000))))
        delay(1)
        signal(a, b)
        delay(5_000)
        assertIs<IcePath.Nominated>(a.ice.path)
        return a to b
    }

    @Test
    fun aPlanForTheCurrentGenerationThatComesWhileARestartIsProposedIsCarriedOutAndSurvivesTheRollback() =
        runTest {
            val network = network()
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            delay(1)
            val current = a.gatherer.round
            val ufrag = a.ice.localCredentials.ufrag
            a.restart()
            a.loop.post(LoopCommand { host, _ -> a.gatherer.gather(GatherPlan(listOf(v4(1, 4000))), current, host) })
            a.gather(GatherPlan(listOf(v4(1, 4001))))
            delay(1)
            assertEquals(ufrag, a.gathered.single { it.candidate.address == v4(1, 4000) }.ufrag)
            assertEquals(setOf(v4(1, 4000), v4(1, 4001)), network.openEnds)
            a.loop.post(LoopCommand { host, now -> a.gatherer.rollback(host, now) })
            delay(1)
            assertEquals(setOf(v4(1, 4000)), network.openEnds)
        }

    /** [a] restarts with the ends 1 (the one there was) and 3, and is to go to 3. */
    private suspend fun moves(
        a: Side,
        b: Side,
    ) {
        a.restart()
        b.restart()
        a.gather(GatherPlan(listOf(v4(1, 4001), v4(3, 4002))), preferred = setOf(v4(3, 0).ip))
        b.gather(GatherPlan(listOf(v4(2, 5001))))
        delay(1)
        signal(a, b)
    }

    /** Whoever nominates: without the head start the pair on the end there was is as fast, and comes first. */
    @Test
    fun aGenerationThatIsToMoveTheDataTriesThePreferredEndsFirst() =
        runTest {
            val network = network()
            val (a, b) = connected(network)
            moves(a, b)
            delay(1_000)
            assertEquals(v4(3, 4002), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base)
            assertEquals(v4(3, 4002), assertIs<IcePath.Nominated>(b.ice.path).pair.remote.address)
            val ours = a.gathered.filter { it.ufrag == a.ice.localCredentials.ufrag }.map { it.candidate }
            assertEquals(v4(3, 4002), ours.maxBy { it.priority }.address, "the peer is told which one is wanted")
        }

    /** A controlling libwebrtc keeps the pair it has when the new one is below it, so also the end that is not preferred has to be above. */
    @Test
    fun everyCandidateOfARestartIsAboveThoseOfItsKindFromBefore() =
        runTest {
            val network = network()
            serveTurn(network)
            val a = Side(this, network, IceRole.Controlled, 1, upperA, upperB)
            a.gather(turn(v4(1, 4000)))
            delay(1_000)
            val before = a.gathered.map { it.candidate }
            a.restart()
            a.gather(turn(v4(1, 4001), v4(3, 4002)), preferred = setOf(v4(3, 0).ip))
            delay(1_000)
            val after = a.gathered.map { it.candidate } - before.toSet()
            assertTrue(before.any { it is IceCandidate.Relayed } && after.any { it is IceCandidate.Relayed })
            for (old in before) {
                for (new in after.filter { it::class == old::class }) assertTrue(new.priority > old.priority, "$new after $old")
            }
        }

    /** The preferred end reaches nobody. The pair there was carries the data for the head start of 1.5 seconds, and then an end like it does. */
    @Test
    fun theOtherEndsAreTriedWhenTheHeadStartIsOver() =
        runTest {
            for (nominating in listOf(IceRole.Controlled, IceRole.Controlling)) {
                val network = network()
                network.net.dropRule =
                    VirtualDatagramNet.DropRule { from, to, _ -> from == v4(3, 4002).toPeerKey() || to == v4(3, 4002).toPeerKey() }
                val (controlled, controlling) = connected(network)
                val (a, b) = if (nominating == IceRole.Controlled) controlled to controlling else controlling to controlled
                val old = assertIs<IcePath.Nominated>(a.ice.path)
                val end = old.pair.local.base
                a.restart()
                b.restart()
                a.gather(GatherPlan(listOf(TransportAddress(end.ip, 4001u), v4(3, 4002))), preferred = setOf(v4(3, 0).ip))
                b.gather(GatherPlan(listOf(TransportAddress(old.pair.remote.address.ip, 5001u))))
                delay(1)
                signal(a, b)
                delay(1_400)
                assertEquals(old.pair, assertIs<IcePath.Restarting>(a.ice.path).previous)
                delay(1_200)
                assertEquals(TransportAddress(end.ip, 4001u), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base)
                assertIs<IcePath.Nominated>(b.ice.path)
            }
        }

    /**
     * The two sides go over to the new pair at different moments. Three seconds after the first data over the new one the old ends are closed: what was on
     * its way has arrived.
     */
    @Test
    fun theEndTheDataHasLeftStaysOpenForWhatIsOnItsWay() =
        runTest {
            val network = network()
            val (a, b) = connected(network)
            moves(a, b)
            delay(1_000)
            assertIs<IcePath.Nominated>(a.ice.path)
            a.sends(1)
            b.sends(1)
            delay(2_990)
            assertTrue(v4(1, 4000) in network.openEnds && v4(2, 5000) in network.openEnds)
            a.sends(2) // more data does not make it longer
            b.sends(2)
            delay(20)
            assertTrue(v4(1, 4000) !in network.openEnds && v4(2, 5000) !in network.openEnds)
        }

    /** A nomination may be lost again and again. Until it arrives the peer sends to the old end, and has it asked for its consent. */
    @Test
    fun theOldEndHearsAPeerThatGoesOverFourSecondsLater() =
        runTest {
            val network = network()
            val (a, b) = connected(network)
            moves(a, b)
            // The peer nominates and gets no answer.
            val old = v4(1, 4000).toPeerKey()
            network.net.dropRule =
                VirtualDatagramNet.DropRule { from, to, _ ->
                    a.ice.path is IcePath.Nominated && to.ipv4 == v4(2, 0).toPeerKey().ipv4 && from != old
                }
            repeat(40) {
                delay(100)
                b.sends(it)
            }
            assertIs<IcePath.Nominated>(a.ice.path)
            assertEquals(
                old,
                assertIs<IcePath.Restarting>(b.ice.path)
                    .previous.remote.address
                    .toPeerKey(),
            )
            network.net.dropRule = VirtualDatagramNet.DropRule { _, _, _ -> false }
            delay(20_000)
            assertEquals(v4(3, 4002), assertIs<IcePath.Nominated>(b.ice.path).pair.remote.address)
            assertEquals((0 until 40).toList(), a.upper.received.map { it.bytes[1].toInt() })
        }

    /** The peer sends no data, so nothing says that it has gone over. Its last word on the old pair was good for thirty seconds, and so is the end. */
    @Test
    fun withoutDataTheOldEndGoesWithTheConsentOfItsPair() =
        runTest {
            val network = network()
            val (a, b) = connected(network)
            moves(a, b)
            delay(1_000)
            assertIs<IcePath.Nominated>(a.ice.path)
            delay(22_000)
            assertTrue(v4(1, 4000) in network.openEnds && v4(2, 5000) in network.openEnds)
            delay(8_000)
            assertTrue(v4(1, 4000) !in network.openEnds && v4(2, 5000) !in network.openEnds)
        }

    /**
     * The restart is answered and none of its pairs works. The old one does, so it goes on past the time of a consent; and when it dies it has thirty
     * seconds from its last answer (RFC 7675 section 5.1), and its silence is noticed before.
     */
    @Test
    fun thePairInUseKeepsTheClockOfItsConsentDuringARestart() =
        runTest {
            val network = network()
            val (a, b) = connected(network)
            val new = setOf(v4(1, 4001), v4(3, 4002), v4(2, 5001)).map { it.toPeerKey() }
            network.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from in new || to in new }
            moves(a, b)
            delay(60_000)
            for (side in listOf(a, b)) {
                assertIs<IcePath.Restarting>(side.ice.path)
                assertFalse(side.ice.isSilent)
            }
            a.sends(1)
            delay(1)
            assertEquals(1, b.upper.received.size)

            network.takeDown(v4(2, 5000))
            delay(11_000)
            assertTrue(a.ice.isSilent)
            assertIs<IcePath.Restarting>(a.ice.path)
            delay(19_001)
            assertEquals(IcePath.Unnominated, a.ice.path)
            assertEquals(DataCarrier.None, a.ice.carrier)
        }

    /**
     * The peer was told of every end, so each answers its checks (RFC 8445 section 7.3), also while the preferred one has its head start. A nomination
     * there is refused with an error (section 7.3.1.5): here the preferred end is deaf at first, and whoever chooses takes the other one, if he can.
     */
    @Test
    fun anEndThatWaitsAnswersAndIsNotNominated() =
        runTest {
            for (role in listOf(IceRole.Controlled, IceRole.Controlling)) {
                val network = network()
                val (controlled, controlling) = connected(network)
                val (a, b) = if (role == IceRole.Controlled) controlled to controlling else controlling to controlled
                val peersOld = assertIs<IcePath.Nominated>(a.ice.path).pair.remote.address
                val old = assertIs<IcePath.Nominated>(a.ice.path).pair.local.base
                val waits = TransportAddress(old.ip, 4001u)
                val preferred = v4(3, 4002).toPeerKey()
                val until = currentTime + 400
                var answers = 0
                network.net.dropRule =
                    VirtualDatagramNet.DropRule { from, to, _ ->
                        if (from == waits.toPeerKey()) answers++
                        currentTime < until && (from == preferred || to == preferred)
                    }
                a.restart()
                b.restart()
                a.gather(GatherPlan(listOf(waits, v4(3, 4002))), preferred = setOf(v4(3, 0).ip))
                b.gather(GatherPlan(listOf(TransportAddress(peersOld.ip, 5001u))))
                delay(1)
                signal(a, b)
                delay(390)
                // The peer asks once, and once more to nominate if the choice is his.
                assertEquals(if (role == IceRole.Controlled) 2 else 1, answers, "as $role")
                assertIs<IcePath.Restarting>(b.ice.path)
                delay(1_000)
                assertEquals(v4(3, 4002), assertIs<IcePath.Nominated>(a.ice.path).pair.local.base, "as $role")
                assertEquals(v4(3, 4002), assertIs<IcePath.Nominated>(b.ice.path).pair.remote.address, "as $role")
            }
        }

    /** The peer may never answer, so the generation in use keeps asking for its consent, and loses it when the peer is gone. */
    @Test
    fun theCurrentGenerationGoesOnWhileARestartIsProposed() =
        runTest {
            val network = network()
            val (a, _) = connected(network)
            a.restart()
            a.gather(GatherPlan(listOf(v4(1, 4001))))
            delay(120_000)
            assertIs<IcePath.Restarting>(a.ice.path)
            network.takeDown(v4(2, 5000))
            delay(60_000)
            assertEquals(IcePath.Unnominated, a.ice.path)
            assertEquals(IceConnectionState.New, a.ice.state)
            a.loop.post(LoopCommand { host, now -> a.gatherer.rollback(host, now) })
            delay(1)
            assertEquals(IceConnectionState.Failed(IceFailureReason.ConsentExpired), a.ice.state)
        }

    /** The peer's checks and its nomination overtake its answer, and it does not send them again. */
    @Test
    fun aCheckForTheProposedGenerationIsAnsweredAndItsNominationHolds() =
        runTest {
            val network = network()
            val (a, b) = connected(network)
            a.restart()
            b.restart()
            a.gather(GatherPlan(listOf(v4(1, 4001))))
            b.gather(GatherPlan(listOf(v4(2, 5001))))
            delay(1)
            b.loop.post(LoopCommand { _, _ -> b.ice.setRemoteCredentials(a.ice.localCredentials) })
            for (g in a.gathered.filter { it.ufrag == a.ice.localCredentials.ufrag }) {
                b.loop.post(LoopCommand { _, _ -> b.ice.addRemoteCandidate(g.candidate) })
            }
            delay(1_000)
            assertEquals(v4(1, 4001), assertIs<IcePath.Nominated>(b.ice.path).pair.remote.address)
            assertEquals(v4(1, 4000), assertIs<IcePath.Restarting>(a.ice.path).previous.local.base)
            // No candidate of the peer's is told: its address is known from its checks.
            a.loop.post(LoopCommand { _, _ -> a.ice.setRemoteCredentials(b.ice.localCredentials) })
            delay(1_000)
            val pair = assertIs<IcePath.Nominated>(a.ice.path).pair
            assertEquals(v4(1, 4001) to v4(2, 5001), pair.local.base to pair.remote.address)
        }

    @Test
    fun aMachineThatThrowsEndsItsOwnLoopAndClosesItsEndsAndTheScopeGoesOn() =
        runTest {
            val network = network()
            val port = network.enter()
            val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
            val heard = ArrayList<String>()
            val upper = PayloadPeer(upperA, upperB)
            val loop =
                driveDatagrams(scope, port, factory) {
                    Driven(
                        upper,
                        object : LoopEnding by LoopEnding.AtOnce {
                            override fun failed(cause: Throwable) {
                                heard += "failed ${cause.message}"
                            }

                            override fun release() {
                                heard += "released"
                            }
                        },
                    )
                }
            loop.post(
                LoopCommand {
                    host,
                    _,
                    ->
                    host.add(v4(1, 4000).toPeerKey(), (port.open(v4(1, 4000), EndFragmentation.Allowed) as EndOpened.Opened).link)
                },
            )
            loop.post(LoopCommand { _, _ -> error("broken") })
            loop.join()
            assertEquals(listOf("failed broken", "released"), heard)
            assertTrue(network.openEnds.isEmpty())
            assertTrue(scope.coroutineContext.job.isActive, "the application's scope is not cancelled")
            scope.coroutineContext.job.cancelAndJoin()
        }

    /** The peer's check to the relay may come before ours leaves it, and without a permission the server drops it. */
    @Test
    fun aRelayLetsThePeerInAsSoonAsItsAddressIsKnown() =
        runTest {
            val network = network()
            val server = serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            val hosts = setOf(v4(1, 0).toPeerKey().ipv4, v4(2, 0).toPeerKey().ipv4)
            network.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from.ipv4 in hosts && to.ipv4 in hosts }
            a.gather(turn(v4(1, 4000)))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1_000)
            assertEquals(0, server.permissionsInstalled)
            signal(a, b)
            delay(1)
            assertEquals(1, server.permissionsInstalled, "the first check from the relay is not due yet")
            delay(1_000)
            assertEquals(1, server.permissionRequests, "and nobody asks twice")
        }

    /** A TURN permission is for an IP address, so another program on the peer's host does reach our relay (RFC 8656 section 9). */
    @Test
    fun aRelayCarriesThePeersDataAndNotThatOfAnotherPortOfItsHost() =
        runTest {
            val network = network()
            serveTurn(network)
            val a = Side(this, network, IceRole.Controlling, 1, upperA, upperB)
            val b = Side(this, network, IceRole.Controlled, 2, upperB, upperA)
            // The two hosts reach each other only through the relay.
            val hosts = setOf(v4(1, 0).toPeerKey().ipv4, v4(2, 0).toPeerKey().ipv4)
            network.net.dropRule = VirtualDatagramNet.DropRule { from, to, _ -> from.ipv4 in hosts && to.ipv4 in hosts }
            a.gather(turn(v4(1, 4000)))
            b.gather(GatherPlan(listOf(v4(2, 5000))))
            delay(1_000)
            signal(a, b)
            delay(10_000)
            val relayed = assertIs<IceCandidate.Relayed>(assertIs<IcePath.Nominated>(a.ice.path).pair.local)

            val stranger = network.net.link(v4(2, 6666).toPeerKey())
            val outbox = DatagramOutbox(stranger, factory, 1, 1500)
            val payload = factory.allocate(2.bytes)
            payload.writeByte(0x16)
            payload.writeByte(66)
            payload.resetForRead()
            outbox.put(relayed.address.toPeerKey(), stranger.local, payload)
            stranger.send(outbox)
            b.loop.post(LoopCommand { _, _ -> }) // a turn of any loop tells the others that something is on its way
            delay(1)
            assertEquals(1, a.ice.waiting, "it came through the relay and nobody vouches for it")

            b.loop.post(LoopCommand { _, _ -> b.upper.send(byteArrayOf(0x16, 1)) })
            a.loop.post(LoopCommand { _, _ -> a.upper.send(byteArrayOf(0x16, 2)) })
            delay(60_000)
            assertEquals(listOf(listOf<Byte>(0x16, 1)), a.upper.received.map { it.bytes.toList() })
            assertEquals(listOf(listOf<Byte>(0x16, 2)), b.upper.received.map { it.bytes.toList() })
        }
}

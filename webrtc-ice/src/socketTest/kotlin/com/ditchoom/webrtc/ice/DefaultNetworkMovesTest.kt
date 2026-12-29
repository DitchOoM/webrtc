@file:OptIn(InternalDatagramLoopApi::class, InternalSocketApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.AroundVpn
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.datagramsim.PayloadPeer
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.beside
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A phone with a mobile network and a Wi-Fi, whose system goes over from one to the other and back while a session runs. The session's sockets are
 * [UdpIceNetwork]'s, on a system that sends by its default network whatever is bound to no other one.
 */
class DefaultNetworkMovesTest {
    private val factory = BufferFactory.Default

    private fun at(
        ip: String,
        port: Int,
    ) = TransportAddress(IpAddress.V4(ip.split('.').fold(0u) { all, part -> (all shl 8) or part.toUInt() }), port.toUShort())

    private inner class Side(
        network: IceNetwork,
        scope: CoroutineScope,
        role: IceRole,
        seed: Int,
        private val names: Pair<PeerKey, PeerKey>,
    ) : GatheringSink {
        val gathered = ArrayList<GatheredCandidate>()
        val upper = PayloadPeer(names.first, names.second)
        val ice = IceMachine(IceAgent(role, Random(seed), IceConfig(bufferFactory = factory)), upper, names.first, names.second)
        private val port = network.enter()
        val gatherer = IceGatherer(port, ice, factory, this, EndFragmentation.Allowed)
        val loop = driveDatagrams(scope, port, factory) { Driven(gatherer) }

        override fun onGathered(gathered: GatheredCandidate) {
            this.gathered += gathered
        }

        override fun onGathered(ufrag: Ufrag) = Unit

        override fun onNotice(notice: IceGatheringNotice) = Unit

        override fun onOpensTooLate(address: IpAddress) = Unit

        override fun onRelayRefusal(refusal: TurnPermissionRefusal) = Unit

        override fun later(command: LoopCommand) = loop.post(command)

        fun gather(vararg at: TransportAddress) =
            loop.post(LoopCommand { host, _ -> gatherer.gather(GatherPlan(at.toList()), gatherer.round, host) })

        fun hears(other: Side) {
            loop.post(LoopCommand { _, _ -> ice.setRemoteCredentials(other.ice.localCredentials) })
            for (g in other.gathered) loop.post(LoopCommand { _, _ -> ice.addRemoteCandidate(g.candidate) })
        }
    }

    private inner class World(
        test: TestScope,
        tells: Boolean = true,
        refusesOthers: Boolean = false,
        around: AroundVpn = AroundVpn.Never,
    ) {
        val mobile = PhoneSystem.Network(101, MOBILE, refusesOthers = refusesOthers)
        val wifi = PhoneSystem.Network(102, WIFI, refusesOthers = refusesOthers)
        private val net = VirtualIceNetwork(factory) { test.currentTime * 1_000_000 }
        val system = PhoneSystem(net, test.backgroundScope, factory, tells).also { it.has(mobile, mobile) }
        val phonesNetwork =
            UdpIceNetwork(
                lazyOf(system.loops),
                object : Clock {
                    override fun now(): Nanos = Nanos(test.currentTime * 1_000_000)

                    override suspend fun sleepUntil(time: Nanos) = delay((time.raw - now().raw) / 1_000_000)
                },
                addresses = lazy { system.addresses(around) },
            )
        private val names = PeerKey.v4(9, 0xC0000201L) to PeerKey.v4(9, 0xC0000202L)
        val phone = Side(phonesNetwork, test.backgroundScope, IceRole.Controlling, 1, names)
        val peer = Side(net, test.backgroundScope, IceRole.Controlled, 2, names.second to names.first)

        init {
            net.net.latencyNanos = 20_000_000
            net.net.dropRule =
                VirtualDatagramNet.DropRule { _, to, _ ->
                    to.toTransportAddress().let { it.ip.toString().startsWith("10.0.1.") && !system.reaches(it) }
                }
        }

        suspend fun connected() {
            phone.gather(at(MOBILE, 4000))
            peer.gather(at(PEER, 5000))
            delay(10)
            phone.hears(peer)
            peer.hears(phone)
            delay(2_000)
            stillConnected()
        }

        /** Data gets from each side to the other within a round trip, over mobile. */
        suspend fun stillConnected() {
            for (side in listOf(phone, peer)) {
                assertTrue(
                    side.ice.state is IceConnectionState.Connected || side.ice.state is IceConnectionState.Completed,
                )
            }
            assertEquals(
                MOBILE,
                (phone.ice.path.carrier as DataCarrier.Riding)
                    .pair.local.localSocket.ip
                    .toString(),
            )
            for ((from, to) in listOf(phone to peer, peer to phone)) {
                val before = to.upper.received.size
                from.loop.post(LoopCommand { _, _ -> from.upper.send(byteArrayOf(0x16, 1)) })
                delay(100)
                assertEquals(before + 1, to.upper.received.size, "from ${if (from === phone) "the phone" else "the peer"}")
            }
        }
    }

    /** The system prefers a Wi-Fi that carries nothing, for longer than an unanswered pair lives, then mobile again, and then once more. */
    @Test
    fun aPathOnMobileLivesWhileTheSystemPrefersADeadWifi() =
        runTest {
            for (refusesOthers in listOf(false, true)) {
                val w = World(this, refusesOthers = refusesOthers)
                w.connected()
                w.wifi.dark = true
                repeat(2) {
                    w.system.has(w.wifi, w.mobile, w.wifi)
                    repeat(6) {
                        delay(10_000)
                        w.stillConnected()
                    }
                    w.system.has(w.mobile, w.mobile, w.wifi)
                    delay(10_000)
                    w.stillConnected()
                }
                assertEquals(listOf<NetworkBinding>(handle(w.mobile.handle)), w.system.opened.map { it.second })
            }
        }

    /** The same address on what is another network to the system: an elevator, and the Wi-Fi is back. */
    @Test
    fun anAddressThatComesBackOnAnotherNetworkIsUsedThere() =
        runTest {
            val w = World(this)
            w.connected()
            w.system.has(null)
            delay(6_000)
            val again = PhoneSystem.Network(103, MOBILE)
            w.system.has(again, again)
            delay(8_000)
            w.stillConnected()
            assertEquals(
                listOf<NetworkBinding>(handle(w.mobile.handle), handle(again.handle)),
                w.system.opened.map { it.second },
            )
            assertEquals(
                1,
                w.system.opened
                    .map { it.first }
                    .distinct()
                    .size,
                "to the peer it is the end it was",
            )
        }

    /** Nobody asks for the socket to be opened again as long as it reaches somebody, whatever is said of the networks. */
    @Test
    fun whatIsSaidOfTheNetworksClosesNoSocketThatWorks() =
        runTest {
            val w = World(this)
            w.connected()
            val other = PhoneSystem.Network(104, MOBILE)
            w.system.has(w.mobile, w.mobile)
            w.system.says(other)
            delay(60_000)
            w.stillConnected()
            assertEquals(1, w.system.opened.size)
        }

    /** The socket was opened before the system had told whose its address is, and the data goes over it. A candidate nobody can reach says nothing about it. */
    @Test
    fun aRefusalOfAnotherAddressOpensNoSocketAgainThatCarries() =
        runTest {
            val w = World(this)
            w.system.says()
            w.connected()
            w.system.says(w.mobile)
            val end = at(MOBILE, 4000).toPeerKey()
            for (why in listOf(DatagramRefusal.PeerRefusal.Unreachable.Network, DatagramRefusal.PeerRefusal.NotPermitted)) {
                w.phone.loop.post(LoopCommand { _, now -> w.phone.gatherer.onPeerRefused(at("10.9.9.9", 9).toPeerKey(), end, why, now) })
                delay(1_000)
                w.stillConnected()
            }
            assertEquals(1, w.system.opened.size)
            // Its own is another matter.
            val gone = DatagramRefusal.PeerRefusal.Unreachable.Network
            w.phone.loop.post(LoopCommand { _, now -> w.phone.gatherer.onPeerRefused(at(PEER, 5000).toPeerKey(), end, gone, now) })
            delay(1_000)
            w.stillConnected()
            assertEquals(
                handle(w.mobile.handle),
                w.system.opened
                    .last()
                    .second,
            )
        }

    /** What the user has put into a VPN does not go beside it: no socket is opened there, and one that is open is not sent from until the VPN has gone. */
    @Test
    fun besideAVpnNothingIsSentAndNothingIsOpened() =
        runTest {
            val w = World(this)
            w.connected()
            val ends = w.phonesNetwork.enter()
            w.system.tunnels(true)
            delay(1_000)
            val before = w.system.sent
            w.phone.loop.post(LoopCommand { _, _ -> w.phone.upper.send(byteArrayOf(0x16, 1)) })
            delay(5_000)
            assertEquals(before, w.system.sent, "neither data nor a question")
            assertEquals(
                NetworkRefusal.BesideVpn,
                assertIs<EndOpened.NotAllowed>(ends.open(at(MOBILE, 4001), EndFragmentation.Allowed)).refusal,
            )
            w.system.tunnels(false)
            delay(1_000)
            w.stillConnected()
            assertIs<EndOpened.Opened>(ends.open(at(MOBILE, 4002), EndFragmentation.Allowed))
            val mobile = handle(w.mobile.handle)
            assertEquals(listOf(mobile, mobile), w.system.opened.map { it.second }, "and the first end is the one it was")
        }

    /** The application's word. */
    @Test
    fun aConnectionThatMayGoAroundAVpnGoesOn() =
        runTest {
            val w = World(this, around = AroundVpn.Allowed)
            w.connected()
            w.system.tunnels(true)
            delay(60_000)
            w.stillConnected()
            assertIs<EndOpened.Opened>(w.phonesNetwork.enter().open(at(MOBILE, 4001), EndFragmentation.Allowed))
        }

    /** An engine that binds to no network, or a system that does not allow it: the socket is opened as the system's routes have it. */
    @Test
    fun anEndThatCannotBeBoundToItsNetworkIsOpenedWithout() =
        runTest {
            for (why in listOf(DatagramRefusal.Pin.Unpinnable, DatagramRefusal.Pin.NotPermitted)) {
                val w = World(this)
                w.system.pins = why
                w.connected()
                assertEquals(listOf<NetworkBinding>(NetworkBinding.DefaultRoute), w.system.opened.map { it.second })
            }
        }

    /** A network that ended while its address was still read has no socket, and says so. */
    @Test
    fun anEndOnANetworkThatIsGoneIsRefused() =
        runTest {
            val w = World(this)
            w.system.pins = DatagramRefusal.Pin.NetworkGone
            val opened = w.phonesNetwork.enter().open(at(MOBILE, 4000), EndFragmentation.Allowed)
            assertEquals(DatagramRefusal.Pin.NetworkGone, assertIs<EndOpened.Refused>(opened).why)
            assertTrue(w.system.opened.isEmpty())
        }

    /** What the tests above are about: on a system that does not say whose an address is, the path goes with the default network. */
    @Test
    fun aSocketBoundToAnAddressAloneGoesWithTheDefaultNetwork() =
        runTest {
            val w = World(this, tells = false)
            w.connected()
            w.wifi.dark = true
            w.system.has(w.wifi, w.mobile, w.wifi)
            delay(60_000)
            assertIs<IceConnectionState.Failed>(w.phone.ice.state)
        }

    private companion object {
        const val MOBILE = "10.0.1.1"
        const val WIFI = "10.0.1.9"
        const val PEER = "10.0.0.7"
    }

    /** Two addresses and one free port among three at each: the next one that is free is taken, and what is asked for by its number is not moved. */
    @Test
    fun anEndHasAPortOfTheRange() =
        runTest {
            val net = VirtualIceNetwork(factory) { currentTime * 1_000_000 }
            val phone = PhoneSystem.Network(101, MOBILE)
            val system = PhoneSystem(net, backgroundScope, factory).also { it.has(phone, phone) }
            val network =
                UdpIceNetwork(lazyOf(system.loops), addresses = lazy { system.addresses() }, ports = IcePorts.Range(7000, 7002))
            val ends = network.enter()

            fun open(port: Int) = ends.open(at(MOBILE, port), EndFragmentation.Allowed)
            assertEquals(7001, assertIs<EndOpened.Opened>(open(7001)).local.port.toInt())
            assertEquals(9000, assertIs<EndOpened.Opened>(open(9000)).local.port.toInt())
            assertEquals(listOf(7000, 7002), List(2) { assertIs<EndOpened.Opened>(open(0)).local.port.toInt() })
            assertEquals(IcePorts.Range(7000, 7002), assertIs<EndOpened.NoPortFree>(open(0)).among)
        }
}

/** The binding to the network of [value], as the socket has it when there is no VPN. */
internal fun handle(value: Long): NetworkBinding =
    (WEBRTC_AROUND_VPN.beside(DefaultRoute.Offline) as BesideDefault.May).on(NetworkPin.Handle(value))

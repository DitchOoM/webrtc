@file:OptIn(InternalDatagramLoopApi::class, InternalSocketApi::class, InternalLinkLoopApi::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.IpParse
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.datagramsim.HostedLoop
import com.ditchoom.datagramsim.VirtualIceNetwork
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.GrantedSocketBuffers
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.InternalLinkLoopApi
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.LinkAddresses
import com.ditchoom.network.MonitorCapability
import com.ditchoom.network.MonitorMechanism
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.ReachResolution
import com.ditchoom.outcome.End
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.NetworkBinding
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.network.BindingPlatform
import com.ditchoom.transport.network.SystemSources
import com.ditchoom.udp.DatagramEngine
import com.ditchoom.udp.DatagramLoops
import com.ditchoom.udp.InternalDatagramLoopApi
import com.ditchoom.udp.LinkBind
import com.ditchoom.udp.LinkGroups
import com.ditchoom.udp.LinkPaths
import com.ditchoom.udp.LinkSpec
import com.ditchoom.udp.LoopEnd
import com.ditchoom.udp.LoopEnded
import com.ditchoom.udp.Opened
import com.ditchoom.udp.Opening
import com.ditchoom.udp.Reopened
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import com.ditchoom.address.IpAddress as SocketIpAddress
import com.ditchoom.network.NetworkId as SystemNetworkId
import com.ditchoom.network.NetworkMonitor as SocketNetworkMonitor
import com.ditchoom.udp.DatagramLoop as SharedLoop
import com.ditchoom.udp.LoopCommand as SharedLoopCommand

/**
 * A phone's system over the virtual network, with a table of routes for each of its networks as Android has them: what a socket writes leaves by the
 * network it is bound to, and by [default] when it is bound to none, whatever its address. A network that is asked to carry another one's address loses the
 * datagram, or knows no way when it [refusesOthers].
 */
internal class PhoneSystem(
    private val net: VirtualIceNetwork,
    scope: CoroutineScope,
    factory: BufferFactory,
    /** Whether this system tells which network has an address. */
    private val tells: Boolean = true,
) {
    class Network(
        val handle: Long,
        vararg val ips: String,
        val refusesOthers: Boolean = false,
    ) {
        /** It is there and nothing gets through. */
        var dark = false
    }

    private val hosting = HostedLoop(net.enter() as ParkedLoop, scope, factory)
    private var networks = emptyList<Network>()
    var default: Network? = null
        private set

    /** The address and the network each socket was opened with. */
    val opened = ArrayList<Pair<TransportAddress, NetworkBinding>>()

    /** How many datagrams were written to a socket of its. */
    var sent = 0
        private set

    /** What the engine says of a socket that is to be bound to a network. */
    var pins: DatagramRefusal.Pin? = null

    private val monitor =
        object : SocketNetworkMonitor {
            override val state = MutableStateFlow<NetworkState>(NetworkState.Offline)
            override val linkAddresses = MutableStateFlow<LinkAddresses>(LinkAddresses.Reported(emptyMap()))
            override val capability = MonitorCapability(MonitorMechanism.PlatformSignalled, ReachResolution.RouteAndInternet)

            override fun close() = Unit
        }

    /** The networks there are from now on, and the one it prefers. */
    fun has(
        default: Network?,
        vararg networks: Network,
    ) {
        this.networks = networks.toList()
        this.default = default
        if (tells) says(*networks)
    }

    /** The default is a VPN over what there is, or is not. */
    fun tunnels(yes: Boolean) {
        monitor.state.value =
            if (yes) {
                NetworkState.Routable(SystemNetworkId.Link(NetworkKind.Vpn(), 900), InternetAccess.Observed.Confirmed)
            } else {
                NetworkState.Offline
            }
    }

    /** What it tells of its networks, true or not. */
    fun says(vararg networks: Network) {
        monitor.linkAddresses.value =
            LinkAddresses.Reported(
                networks.associate {
                    SystemNetworkId.Link(NetworkKind.Other(""), it.handle) to
                        it.ips.map(::parsed).toSet()
                },
            )
    }

    private fun parsed(ip: String): SocketIpAddress = (SocketIpAddress.parse(ip) as IpParse.Parsed).address

    /** It sends from the default network's address, if it has one. */
    fun addresses(
        around: AroundVpn = AroundVpn.Never,
        sources: () -> SystemSources = { SystemSources.Untold },
    ): HostAddresses =
        HostAddresses(
            HostMonitor.Of(monitor, {}) { InterfaceChangeTrigger.Signalled(emptyFlow()) },
            around = around,
            platform = BindingPlatform.Android,
            sourcesNow = sources,
        )

    /** Whether something for [end] gets in. */
    fun reaches(end: TransportAddress): Boolean = networks.any { end.ip.toString() in it.ips && !it.dark }

    private fun networkFor(binding: NetworkBinding): Network? =
        when (binding) {
            is NetworkBinding.To -> networks.firstOrNull { NetworkPin.Handle(it.handle) == binding.pin }
            is NetworkBinding.DefaultRoute -> default
        }

    private val engine =
        object : DatagramEngine {
            override fun openWithoutWaiting(spec: LinkSpec): Opening = Opening.Settled(open(spec))

            override fun open(spec: LinkSpec): Opened {
                val at = (spec.bind as LinkBind.At).end.toTransportAddress()
                val refused = pins
                if (refused != null && spec.binding != NetworkBinding.DefaultRoute) return Opened.Refused(refused)
                if (networkFor(spec.binding) == null && spec.binding != NetworkBinding.DefaultRoute) {
                    return Opened.Refused(DatagramRefusal.Pin.NetworkGone)
                }
                return when (val end = hosting.open(at, EndFragmentation.Allowed)) {
                    is EndOpened.Refused -> Opened.Refused(end.why as DatagramRefusal.OpenRefusal)
                    is EndOpened.NoPortFree -> Opened.Refused(DatagramRefusal.Address.InUse)
                    is EndOpened.NotAllowed -> error("the virtual network has no VPN")
                    is EndOpened.Opened -> {
                        opened += end.local to spec.binding
                        Opened.Link(
                            Socket(end.local, spec.binding, end.link),
                            OneSocket,
                            LinkGroups,
                            end.local.toPeerKey(),
                            GrantedSocketBuffers.NotReported,
                        )
                    }
                }
            }
        }

    private object OneSocket : LinkPaths {
        override fun reopen(): Reopened = Reopened.LinkClosed
    }

    private inner class Socket(
        private val local: TransportAddress,
        private val binding: NetworkBinding,
        private val inner: DatagramLink,
    ) : DatagramLink by inner {
        override fun send(records: SendRecords): SendResult {
            sent += records.count
            val by = networkFor(binding)
            val isIts = by != null && local.ip.toString() in by.ips
            if (by != null && isIts && !by.dark) return inner.send(records)
            val outcome =
                if (by == null || (!isIts && by.refusesOthers)) {
                    RecordOutcome.Refused(DatagramRefusal.PeerRefusal.Unreachable.Network)
                } else {
                    RecordOutcome.Sent
                }
            for (i in 0 until records.count) records.settle(i, outcome)
            return SendResult.Took(records.count)
        }
    }

    val loops: DatagramLoops =
        object : DatagramLoops {
            override val engine: DatagramEngine get() = this@PhoneSystem.engine
            override val running = 1

            override fun host(
                machine: DatagramMachine,
                options: HostOptions,
                ended: LoopEnded,
            ): SharedLoop {
                val hosted =
                    hosting.host(machine) { how ->
                        ended.ended(
                            when (how) {
                                HostedEnd.Closed -> LoopEnd.Closed
                                is HostedEnd.Threw -> LoopEnd.MachineThrew(End.Threw(how.cause))
                            },
                        )
                    }
                return object : SharedLoop {
                    override fun post(command: SharedLoopCommand) =
                        hosted.post(
                            object : LoopCommand {
                                override fun run(
                                    host: com.ditchoom.io.datagram.DatagramHost,
                                    now: com.ditchoom.sansio.Nanos,
                                ) = command.run(host, now)

                                override fun ended() = command.gone(LoopEnd.Closed)
                            },
                        )

                    override fun close() = hosted.close()
                }
            }

            override fun close() = Unit

            override suspend fun close(how: Shutdown): ShutdownReport = ShutdownReport.Clean
        }
}

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.stun.EntropyRandom
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The two IP address families. */
public enum class IpFamily { V4, V6 }

public val IpAddress.ipFamily: IpFamily
    get() =
        when (this) {
            is IpAddress.V4 -> IpFamily.V4
            is IpAddress.V6 -> IpFamily.V6
        }

/** The link-local mDNS group of this family (RFC 6762 section 3): `224.0.0.251` or `ff02::fb`. */
internal val IpFamily.mdnsGroup: IpAddress
    get() =
        when (this) {
            IpFamily.V4 -> IpAddress.V4(0xE00000FBu)
            IpFamily.V6 -> IpAddress.V6(0xFF02_0000_0000_0000uL, 0xFBuL)
        }

/**
 * Names for this host's addresses, and the addresses behind other hosts' names: both halves of RFC 8828's `<uuid>.local` privacy
 * over one end per family on the mDNS port. One endpoint serves any number of sessions, on a loop of its own, and lives as long as
 * [scope]: a peer may ask for a name long after the session that signalled it moved on.
 *
 * It hears and asks on every interface of this host that has an address of the family; interfaces that came are found by the next
 * call. On Android the application holds a `WifiManager.MulticastLock` for as long as names are to be heard on Wi-Fi, and on iOS,
 * tvOS and watchOS it needs the multicast networking entitlement: without them the group is silent, and nothing says so.
 *
 * The group's end is opened by the first call that needs it. Where it cannot be, [advertise] declines and [resolve] finds nothing.
 */
public class MdnsEndpoint internal constructor(
    scope: CoroutineScope,
    network: IceNetwork,
    private val families: List<IpFamily>,
    factory: BufferFactory,
    private val queryTimeout: Duration,
    onResponse: (MdnsResponse) -> Unit,
    private val random: Random,
) : MdnsResolver,
    MdnsAdvertiser {
    public constructor(
        scope: CoroutineScope,
        network: IceNetwork,
        families: List<IpFamily> = IpFamily.entries,
        factory: BufferFactory = networkBuffer(),
        queryTimeout: Duration = DEFAULT_MDNS_QUERY_TIMEOUT,
    ) : this(scope, network, families, factory, queryTimeout, {}, EntropyRandom())

    /** [onResponse] sees every decision of the responder, on the loop. The payload of an answer is lent for the call. */
    @InternalIceApi
    public constructor(
        scope: CoroutineScope,
        network: IceNetwork,
        families: List<IpFamily>,
        factory: BufferFactory,
        onResponse: (MdnsResponse) -> Unit,
    ) : this(scope, network, families, factory, DEFAULT_MDNS_QUERY_TIMEOUT, onResponse, EntropyRandom())

    private sealed interface GroupEnd {
        class Open(
            val local: TransportAddress,
            val reach: GroupReach,
        ) : GroupEnd

        data object Unavailable : GroupEnd
    }

    private val port = network.enter()
    private val responder = MdnsResponder(factory)
    private val machine = MdnsMachine(responder, factory, onResponse)

    // On the loop only.
    private val ends = HashMap<IpFamily, GroupEnd.Open>()
    private val names = HashMap<IpAddress, MdnsHostName>()

    private val loop =
        driveDatagrams(scope, port, factory) { Driven(machine, goodbye()) }

    private fun goodbye() =
        object : LoopEnding {
            override val budget: Duration get() = GOODBYE_BUDGET

            override fun begin(now: Nanos) {
                for ((address, name) in names) ends[address.ipFamily]?.let { machine.withdraw(name, it.local.toPeerKey()) }
            }

            override fun isOver(): Boolean = machine.isQuiet

            override fun release() = machine.release()
        }

    private suspend fun <T> onLoop(
        otherwise: T,
        run: (DatagramHost, Nanos) -> T,
    ): T {
        val done = CompletableDeferred<T>()
        loop.post(
            object : LoopCommand {
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) {
                    done.complete(run(host, now))
                }

                override fun ended() {
                    done.complete(otherwise)
                }
            },
        )
        return done.await()
    }

    /**
     * The name of [address], answered for from now on. One address keeps one name as long as the endpoint lives: two names for one
     * interface would tell an observer that they belong together.
     */
    override suspend fun advertise(address: IpAddress): MdnsAdvertisement {
        if (address.ipFamily !in families) return MdnsAdvertisement.Declined(MdnsDeclineReason.UnsupportedFamily)
        return onLoop(MdnsAdvertisement.Declined(MdnsDeclineReason.NoResponder)) { host, _ ->
            when (endFor(address.ipFamily, host)) {
                GroupEnd.Unavailable -> MdnsAdvertisement.Declined(MdnsDeclineReason.GroupUnavailable)
                is GroupEnd.Open -> {
                    val name = names.getOrPut(address) { MdnsHostName.random(random) }
                    responder.advertise(name, address)
                    MdnsAdvertisement.Advertised(name)
                }
            }
        }
    }

    /** Stops answering for [name] and says so to the group. */
    public suspend fun withdraw(name: MdnsHostName) {
        onLoop(Unit) { _, _ ->
            val address = names.entries.firstOrNull { it.value == name }?.key
            if (address != null) {
                names.remove(address)
                ends[address.ipFamily]?.let { machine.withdraw(name, it.local.toPeerKey()) }
            }
        }
    }

    override suspend fun resolve(hostname: String): MdnsResolution {
        if (!hostname.endsWith(MdnsHostName.SUFFIX, ignoreCase = true)) return MdnsResolution.Unresolved
        for (family in families) {
            val resolution = ask(hostname, family)
            if (resolution is MdnsResolution.Resolved) return resolution
        }
        return MdnsResolution.Unresolved
    }

    private suspend fun ask(
        hostname: String,
        family: IpFamily,
    ): MdnsResolution {
        val found = CompletableDeferred<MdnsResolution>()
        loop.post(
            object : LoopCommand {
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) {
                    when (val end = endFor(family, host)) {
                        GroupEnd.Unavailable -> ended()
                        is GroupEnd.Open -> machine.query(hostname, end.local.toPeerKey(), queryTimeout, now) { found.complete(it) }
                    }
                }

                override fun ended() {
                    found.complete(MdnsResolution.Unresolved)
                }
            },
        )
        return found.await()
    }

    /** The end that hears [family]'s group, opened now if there is none; what cannot be opened is tried again by the next call. */
    private fun endFor(
        family: IpFamily,
        host: DatagramHost,
    ): GroupEnd {
        val open = ends[family]
        if (open != null && machine.hears(open.local.toPeerKey())) return reached(family, open)
        return when (val opened = port.openGroup(family.mdnsGroup, MDNS_UDP_PORT.toUShort())) {
            is GroupOpened.Refused -> GroupEnd.Unavailable
            is GroupOpened.Opened -> {
                host.add(opened.local.toPeerKey(), opened.link)
                reached(family, GroupEnd.Open(opened.local, opened.reach).also { ends[family] = it })
            }
        }
    }

    /** [end] on the interfaces there are now. */
    private fun reached(
        family: IpFamily,
        end: GroupEnd.Open,
    ): GroupEnd {
        val interfaces = end.reach.interfaces()
        machine.joined(end.local.toPeerKey(), TransportAddress(family.mdnsGroup, MDNS_UDP_PORT.toUShort()).toPeerKey(), interfaces)
        return if (interfaces.isEmpty()) GroupEnd.Unavailable else end
    }

    /** Says goodbye for every name, closes the ends and returns when both are done. */
    public suspend fun close() {
        loop.stop()
        loop.join()
    }

    private companion object {
        val GOODBYE_BUDGET = 1.seconds
    }
}

/** How long a query waits for an answer on each family; a host on the link answers well under a second. */
public val DEFAULT_MDNS_QUERY_TIMEOUT: Duration = 2.seconds

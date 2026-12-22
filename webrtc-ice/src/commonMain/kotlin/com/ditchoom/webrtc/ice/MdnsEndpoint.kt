package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.LinkFacts
import com.ditchoom.io.datagram.LinkGroupReach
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
@InternalIceApi
public enum class IpFamily { V4, V6 }

@InternalIceApi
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
 * tvOS and watchOS it needs the multicast networking entitlement: without them the group is silent. [check] finds that out as far as one host can.
 *
 * The group's end is opened by the first call that needs it. Where it cannot be, [advertise] declines and [resolve] finds nothing.
 */
@InternalIceApi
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
            val family: IpFamily,
            val reach: GroupReach,
            val needs: LinkGroupReach,
        ) : GroupEnd

        data object Unavailable : GroupEnd
    }

    private val port = network.enter()
    private val responder = MdnsResponder(factory)
    private val machine = MdnsMachine(responder, factory, onResponse)

    // On the loop only.
    private val ends = HashMap<IpFamily, GroupEnd.Open>()
    private val names = HashMap<IpAddress, MdnsHostName>()

    /** When the interfaces of a family's group were read last. A list of them takes the system milliseconds, and names are asked for by the dozen. */
    private val readAt = HashMap<IpFamily, Nanos>()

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
            when (endFor(address.ipFamily, host, mustReach = { it.isThisHost(address) })) {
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

    /**
     * Asks the group for [name] as a peer would and waits [NAME_CHECK_TIME] for this endpoint's own answer to come back. That proves the
     * way out of this host and into it, not that the network carries multicast from one host to another: no host can find that out alone.
     */
    override suspend fun check(name: MdnsHostName): MdnsNameCheck =
        when (val end = onLoop(GroupEnd.Unavailable) { _, _ -> endOf(name) }) {
            GroupEnd.Unavailable -> MdnsNameCheck.NotChecked
            is GroupEnd.Open -> {
                val answered = ask(name.value, listOf(end.family), NAME_CHECK_TIME) is MdnsResolution.Resolved
                when {
                    // The name was withdrawn or the endpoint closed meanwhile: nothing is left to warn of.
                    onLoop(GroupEnd.Unavailable) { _, _ -> endOf(name) } == GroupEnd.Unavailable -> MdnsNameCheck.NotChecked
                    !answered && end.needs == LinkGroupReach.NeedsEntitlement -> MdnsNameCheck.Doubtful(MdnsDoubt.AppleMulticastEntitlement)
                    !answered -> MdnsNameCheck.Doubtful(MdnsDoubt.NoMulticast)
                    end.needs != LinkGroupReach.NeedsMulticastLock || hearsOthers(end) -> MdnsNameCheck.Answered
                    else -> MdnsNameCheck.Doubtful(MdnsDoubt.NoMulticastLockOrNoNeighbour)
                }
            }
        }

    /** The end [name] is answered for on. */
    private fun endOf(name: MdnsHostName): GroupEnd =
        names.entries.firstOrNull { it.value == name }?.let { ends[it.key.ipFamily] } ?: GroupEnd.Unavailable

    private suspend fun hearsOthers(end: GroupEnd.Open): Boolean {
        val heard = CompletableDeferred<Boolean>()
        loop.post(
            object : LoopCommand {
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) = machine.watch(end.local.toPeerKey(), NAME_CHECK_TIME, now) { heard.complete(it) }

                override fun ended() {
                    heard.complete(true) // nothing is left to warn of
                }
            },
        )
        return heard.await()
    }

    override suspend fun resolve(hostname: String): MdnsResolution {
        if (!hostname.endsWith(MdnsHostName.SUFFIX, ignoreCase = true)) {
            return MdnsResolution.Unresolved(MdnsUnresolvedReason.NotALocalName)
        }
        return ask(hostname, families, queryTimeout)
    }

    /** Asks every group at once, because a name does not say which kind of address it has, and answers with the first that is told. */
    private suspend fun ask(
        hostname: String,
        families: List<IpFamily>,
        budget: Duration,
    ): MdnsResolution {
        val found = CompletableDeferred<MdnsResolution>()
        val silent = ArrayList<MdnsUnresolvedReason>()

        /** On the loop. */
        fun heard(resolution: MdnsResolution) {
            when (resolution) {
                is MdnsResolution.Resolved -> found.complete(resolution)
                is MdnsResolution.Unresolved -> {
                    silent += resolution.reason
                    // A group that was asked says more than one that there is not.
                    val why = silent.firstOrNull { it != MdnsUnresolvedReason.GroupUnavailable } ?: MdnsUnresolvedReason.GroupUnavailable
                    if (silent.size == families.size) found.complete(MdnsResolution.Unresolved(why))
                }
            }
        }
        loop.post(
            object : LoopCommand {
                override fun run(
                    host: DatagramHost,
                    now: Nanos,
                ) {
                    for (family in families) {
                        when (val end = endFor(family, host)) {
                            GroupEnd.Unavailable -> heard(MdnsResolution.Unresolved(MdnsUnresolvedReason.GroupUnavailable))
                            is GroupEnd.Open -> machine.query(hostname, end.local.toPeerKey(), budget, now, ::heard)
                        }
                    }
                }

                override fun ended() {
                    found.complete(MdnsResolution.Unresolved(MdnsUnresolvedReason.ResolverClosed))
                }
            },
        )
        return found.await()
    }

    /** The end that hears [family]'s group, opened now if there is none; what cannot be opened is tried again by the next call. */
    private fun endFor(
        family: IpFamily,
        host: DatagramHost,
        mustReach: (GroupReach) -> Boolean = { true },
    ): GroupEnd {
        val open = ends[family]
        if (open != null && machine.hears(open.local.toPeerKey())) return reached(open, mustReach)
        return when (val opened = port.openGroup(family.mdnsGroup, MDNS_UDP_PORT.toUShort())) {
            is GroupOpened.Refused -> GroupEnd.Unavailable
            is GroupOpened.Opened -> {
                host.add(opened.local.toPeerKey(), opened.link)
                reached(
                    GroupEnd.Open(opened.local, family, opened.reach, opened.link.info[LinkFacts.Groups]).also { ends[family] = it },
                    mustReach,
                )
            }
        }
    }

    /** [end] on the interfaces there are, read again when that was a while ago or [mustReach] says that one is missing. */
    private fun reached(
        end: GroupEnd.Open,
        mustReach: (GroupReach) -> Boolean,
    ): GroupEnd {
        val now = port.now()
        val readAt = readAt[end.family]
        if (readAt != null && now.raw - readAt.raw < REREAD.inWholeNanoseconds && mustReach(end.reach)) return end
        val group = TransportAddress(end.family.mdnsGroup, MDNS_UDP_PORT.toUShort()).toPeerKey()
        val interfaces = machine.joined(end.local.toPeerKey(), group, end.reach)
        if (interfaces.isEmpty()) return GroupEnd.Unavailable
        this.readAt[end.family] = now
        return end
    }

    /** Says goodbye for every name, closes the ends and returns when both are done. */
    public suspend fun close() {
        loop.stop()
        loop.join()
    }

    private companion object {
        val GOODBYE_BUDGET = 1.seconds

        /** How old a list of interfaces may be. */
        val REREAD = 1.seconds
    }
}

/**
 * How long [MdnsEndpoint.check] waits, on the endpoint's clock: for its own answer, which has no network to cross, and on Android for a sign
 * of any other host as well.
 */
@InternalIceApi
public val NAME_CHECK_TIME: Duration = 2.seconds

/** How long a name is asked for, three times in all. A host on the link answers in milliseconds; what takes longer was lost and asked for again. */
@InternalIceApi
public val DEFAULT_MDNS_QUERY_TIMEOUT: Duration = 4.seconds

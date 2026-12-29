@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webrtc

import com.ditchoom.address.AroundVpn
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import com.ditchoom.transport.BesideDefault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.network.CarryingEnd
import com.ditchoom.transport.network.PathAnswers
import com.ditchoom.transport.network.RouteChoice
import com.ditchoom.transport.network.RouteEvent
import com.ditchoom.transport.network.RouteLeads
import com.ditchoom.transport.network.RouteOrder
import com.ditchoom.transport.network.RoutePauses
import com.ditchoom.transport.network.RouteWake
import com.ditchoom.transport.network.Seat
import com.ditchoom.transport.network.ToTell
import com.ditchoom.transport.network.Turn
import com.ditchoom.transport.network.beside
import com.ditchoom.transport.network.defaultRouteOf
import com.ditchoom.webrtc.ice.AddressNetwork
import com.ditchoom.webrtc.ice.DataCarrier
import com.ditchoom.webrtc.ice.DefaultNetwork
import com.ditchoom.webrtc.ice.GatheringRound
import com.ditchoom.webrtc.ice.IceConnectionState
import com.ditchoom.webrtc.ice.IceGatherer
import com.ditchoom.webrtc.ice.IceMachine
import com.ditchoom.webrtc.ice.LocalInterface
import com.ditchoom.webrtc.ice.NetworkId
import com.ditchoom.webrtc.ice.SecondOn
import com.ditchoom.webrtc.ice.carrier
import com.ditchoom.webrtc.ice.isGatherable
import com.ditchoom.webrtc.ice.localSocket
import com.ditchoom.webrtc.stun.IpAddress
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.network.NetworkId as SystemNetworkId

/**
 * The networks of this host as one session sees them: which one carries the data, and when the peer is to be offered another. When, and for what, is decided
 * by socket's [RouteChoice], as for QUIC. Here is only what is ICE's own: which address is on which network, what the peer can still be told, and that
 * going somewhere is an offer ([ask]) which the application carries. An offer adds a way and ends none, so what carries goes on until the peer has answered.
 *
 * Confined to the session's loop.
 */
internal class SessionRoutes(
    private val ice: IceMachine,
    private val gatherer: IceGatherer,
    private val around: AroundVpn,
    /** A restart may help, for this reason. */
    private val ask: (RestartReason) -> Unit,
    /** Nothing comes over what carries, and no other address is known. The system may have one and not have said so. */
    private val lookAgain: () -> Unit,
) {
    private val choice = RouteChoice(PAUSES, BY_OFFER, { pause, _ -> pause }, around, NOWHERE, NetworkState.Unknown)

    // ------------------------------------------------------------------------------------------------ what the host has

    /** All its addresses, as they were told last; nothing without a monitor. */
    private var onHost: List<LocalInterface> = emptyList()

    /** What of them a candidate can stand on. */
    var usable: List<LocalInterface> = emptyList()
        private set

    /** Whether something a choice depends on may be another since the last [look]. */
    private enum class News { None, Some }

    private var news = News.None

    /** That ICE stands on nothing the host has, has failed, or looks for its path without an address it cannot tell: an offer is wanted now, for [why]. */
    private sealed interface Cut {
        data object None : Cut

        class For(
            val why: RestartReason,
        ) : Cut
    }

    private var cut: Cut = Cut.None

    /** The host has [interfaces]; it has them for the first time, so nothing has changed yet. */
    fun hasAtFirst(interfaces: List<LocalInterface>) {
        onHost = interfaces
        usable = interfaces.filter { it.isGatherable }
    }

    /** Other than [hasAtFirst] this may have cut off what carries. */
    fun has(interfaces: List<LocalInterface>) {
        hasAtFirst(interfaces)
        somethingChanged()
    }

    /** After [has], when the gatherer has done what it can: whether that leaves the session on nothing. */
    fun weighCut() {
        if (usable.isNotEmpty() && (isCutOff() || lacksInSearch())) cut = Cut.For(RestartReason.Addresses(usable.ips()))
    }

    /** A socket opens at [address] now, and the peer cannot be told. One that is cut off waits for nothing. */
    fun opensTooLate(address: IpAddress) {
        if (isCutOff()) cut = Cut.For(RestartReason.Opens(address))
        somethingChanged()
    }

    /** The peer can be told, a search has ended, a path was found: the next [look] weighs all again. */
    fun somethingChanged() {
        news = News.Some
    }

    /** A restart ended without a pair, and the data goes on over the one there was. What the restart was for is still wanted, at the pace of the plan. */
    fun restartFoundNothing() {
        if (usable.isNotEmpty()) ask(RestartReason.Addresses(usable.ips()))
    }

    private fun isCutOff() = ice.state is IceConnectionState.Failed || !ice.standsOn(onHost)

    /** Whether an offer was asked for because the search under way does not know of an address: once for each. */
    private sealed interface Lack {
        data object NotTold : Lack

        data class ToldIn(
            val round: GatheringRound,
        ) : Lack
    }

    private var lack: Lack = Lack.NotTold

    /**
     * Whether a search for a pair does not know of an address that came during it and cannot tell the peer of it any more. One that moves a pair which
     * works has its time first, and [RouteEvent.Untold] is for the address after it.
     */
    private fun lacksInSearch(): Boolean {
        if (association == Association.None || !ice.isSearching || ice.isOnItsWay || !gatherer.lacks()) return false
        val now = Lack.ToldIn(gatherer.round)
        if (lack == now) return false
        lack = now
        return true
    }

    enum class Association { None, ThereIsOne }

    private var association = Association.None

    // ------------------------------------------------------------------------------------------------ the default network

    private var default: DefaultNetwork = DefaultNetwork.Untold

    /** The last default network there was, and the other one before it. */
    private var latest: DefaultNetwork = DefaultNetwork.Untold
    private var former: DefaultNetwork = DefaultNetwork.Untold

    /** Its addresses that an offer has been asked for, since it is the default one. */
    private var askedFor: Set<IpAddress> = emptySet()

    /** The system sends by [network] now. */
    fun defaultIs(network: DefaultNetwork) {
        default = network
        somethingChanged()
        // The data may stay beside a VPN that came up, but nothing goes there anew: a way beside it is not kept ready to go to.
        val isBesideRefused = around.beside(defaultRouteOf(system())) is BesideDefault.No
        gatherer.keepSecondOn(if (network is DefaultNetwork.Is && isBesideRefused) SecondOn.Only(network.addresses) else SecondOn.Any)
        if (network !is DefaultNetwork.Is) return
        val before = latest
        if (before is DefaultNetwork.Is && before.id == network.id) {
            // All it ever had: the system may take its addresses back before it names the next network, and the pair in use is on one of them.
            latest = network.copy(addresses = before.addresses + network.addresses)
            return
        }
        latest = network
        if (before is DefaultNetwork.Is) {
            former = before
            askedFor = emptySet()
        }
    }

    /** The address of ours the data leaves from. */
    private sealed interface Standing {
        data object Nowhere : Standing

        class At(
            val address: IpAddress,
        ) : Standing
    }

    private fun standing(): Standing =
        when (val carrier = ice.path.carrier) {
            is DataCarrier.Riding -> Standing.At(carrier.pair.local.localSocket.ip)
            DataCarrier.None -> Standing.Nowhere
        }

    /**
     * The addresses to move to: those of the default network, when the pair in use still stands on the one before it. A phone that is back on its Wi-Fi
     * keeps mobile for some seconds only, and tells nobody when it ends. A pair on any other network stays where it is.
     */
    private fun wayOn(): Set<IpAddress> {
        val now = default as? DefaultNetwork.Is ?: return emptySet()
        val before = former as? DefaultNetwork.Is ?: return emptySet()
        val at = standing() as? Standing.At ?: return emptySet()
        return if (before.carries(at.address) && !now.carries(at.address)) now.gatherable else emptySet()
    }

    // ------------------------------------------------------------------------------------------------ where an offer is to lead

    /** Whether what carries is silent and an offer was asked for because of it: then whatever answers first is right. */
    val isStranded: Boolean get() = ice.answers is PathAnswers.Silent && told is Told.AnotherWay

    private fun hasAnother() = usable.any { !ice.standsOn(listOf(it)) }

    /**
     * The addresses that come first in a restart of a pair that works: those of the network it is to move to, and if it is to stay those of the network it
     * is on. None when the pair is silent.
     */
    fun preferred(): Set<IpAddress> {
        if (isStranded) return emptySet()
        val way = wayOn()
        if (way.isNotEmpty()) return way
        if (ice.isSilent) return emptySet()
        val at = (standing() as? Standing.At)?.address ?: return emptySet()
        val stays =
            when (val network = gatherer.networkOf(at)) {
                AddressNetwork.NotKnown -> setOf(at)
                is AddressNetwork.Is -> usable.ips().filterTo(LinkedHashSet()) { gatherer.networkOf(it) == network }
            }
        return if (usable.any { it.address.ip !in stays }) stays else emptySet()
    }

    /** A restart that is under way for another reason goes to the default network as well, unless the pair is silent. */
    fun preferTheDefault() {
        if (!isStranded && (ice.hasProposal || ice.isSearching)) wayOn().let { if (it.isNotEmpty()) gatherer.prefer(it) }
    }

    // ------------------------------------------------------------------------------------------------ the choice

    /** Whom the silence that stands was told, and when to read the addresses again: the one that was offered may be gone before a pair is found. */
    private sealed interface Told {
        data object Nobody : Told

        sealed interface At : Told {
            val time: Nanos
        }

        /** No other address was known. */
        class NoOther(
            override val time: Nanos,
        ) : At

        /** There was another one, and an offer was asked for. */
        class AnotherWay(
            override val time: Nanos,
        ) : At
    }

    private var told: Told = Told.Nobody
    private var moves = 0
    private var takeOvers = 0

    /** The system has a network again or a better one. What owes an answer is asked at once; [lost] says what a restart is for if the path is gone. */
    fun gotBetter(
        lost: Boolean,
        now: Nanos,
    ) {
        val answers = if (lost && ice.answers is PathAnswers.InTime) PathAnswers.Late(0) else ice.answers
        choice.on(now, RouteEvent.Look(carrier(), answers, system()))
        if (choice.on(now, RouteEvent.Hint) is RouteOrder.Ask) ice.hintNetworkBetter()
        if (lost && usable.isNotEmpty() && cut == Cut.None) cut = Cut.For(RestartReason.BetterNetwork(usable.ips()))
    }

    /** After each flush, and it costs nothing while the pair answers and nothing has changed. Answers when to look again. */
    fun look(
        now: Nanos,
        associated: Association,
    ): DatagramWake {
        association = associated
        if (lacksInSearch()) cut = Cut.For(RestartReason.Addresses(usable.ips()))
        if (ice.takeOvers != takeOvers) {
            // The data is on the second pair already. The offer is for a peer that does not follow it there, and for another second one.
            takeOvers = ice.takeOvers
            if (cut == Cut.None) cut = Cut.For(RestartReason.Silence(usable.ips()))
        }
        val due = (choice.wake() as? RouteWake.At)?.let { it.time.raw <= now.raw } == true
        if (ice.routeMoves != moves) news = News.Some
        val quiet = ice.answers is PathAnswers.InTime && told == Told.Nobody
        if (quiet && cut == Cut.None && news == News.None && !due) return wake(DatagramWake.Idle)
        weigh(now, due)
        val wake = wake(silence(now))
        return if (ice.hasCommands) wake.earlier(DatagramWake.at(now)) else wake // a hint that waited is for the next flush
    }

    private fun wake(silence: DatagramWake): DatagramWake =
        when (val at = choice.wake()) {
            is RouteWake.Never -> silence
            is RouteWake.At -> silence.earlier(DatagramWake.at(at.time))
        }

    private fun weigh(
        now: Nanos,
        due: Boolean,
    ) {
        moves = ice.routeMoves
        choice.on(now, RouteEvent.Look(carrier(), ice.answers, system()))
        choice.on(now, RouteEvent.Beside(beside()))
        if (news == News.Some || due) {
            news = News.None
            // One offer tells the peer of everything.
            if (choice.on(now, found()) is RouteOrder.CarryHome || choice.on(now, RouteEvent.Untold(untold())) is RouteOrder.Tell) {
                askedFor = askedFor + wayOn()
                ask(RestartReason.Move())
            }
        }
        while (due) {
            val order = choice.on(now, RouteEvent.Time)
            if (order is RouteOrder.Nothing) break
            if (order is RouteOrder.Ask) ice.hintNetworkBetter()
        }
        val why = (cut as? Cut.For)?.why ?: return
        cut = Cut.None
        choice.on(now, RouteEvent.Offered)
        ask(why)
    }

    /**
     * To the default network, once for each address that has, however often this is asked, and not while a restart is under way that may take the data
     * there.
     */
    private fun found(): RouteEvent {
        val to = wayOn()
        val moves = to.any { it !in askedFor } && !ice.isOnItsWay && (!(ice.hasProposal || ice.isSearching) || gatherer.missed(to))
        return RouteEvent.Found(
            ice.routeMoves.toLong(),
            if (moves &&
                association == Association.ThereIsOne
            ) {
                RouteLeads.Elsewhere
            } else {
                RouteLeads.Here
            },
        )
    }

    /**
     * An address the peer cannot be told of any more, because a pair is nominated or the end of the candidates was told (RFC 8838 section 13: "adding new
     * candidates to the negotiation is possible only through an ICE restart"). The data goes on over the pair there is (RFC 8445 section 9), and
     * [preferred] keeps it on its network.
     */
    private fun untold(): ToTell {
        val lacks = association == Association.ThereIsOne && !ice.hasProposal && !ice.isSearching && !isCutOff() && gatherer.lacks()
        return if (lacks) ToTell.AnEnd else ToTell.Nothing
    }

    /** What is ordered for a silence. ICE offers all its ends at once, so a network beside and a new end on the same one are the same offer. */
    private fun silence(now: Nanos): DatagramWake {
        val silent = ice.answers as? PathAnswers.Silent
        if (silent == null) {
            told = Told.Nobody
            return DatagramWake.Idle
        }
        val before = told
        val order = choice.next()
        if ((order is RouteOrder.CarryBeside || order is RouteOrder.Renew) && hasAnother()) {
            if (order is RouteOrder.Renew) choice.on(now, RouteEvent.Renewed(silent.stop))
            told = Told.AnotherWay(now)
            choice.on(now, RouteEvent.Offered)
            ask(RestartReason.Silence(usable.ips()))
        } else if (before !is Told.At || now.raw >= before.time.after(LOOK_AGAIN).raw) {
            told = if (before is Told.AnotherWay) Told.AnotherWay(now) else Told.NoOther(now)
            lookAgain()
        }
        val again = (told as Told.At).time.after(LOOK_AGAIN)
        return if (ice.isSearching) DatagramWake.at(again) else DatagramWake.Idle
    }

    // ------------------------------------------------------------------------------------------------ ICE's words in those of the choice

    private fun carrier(): CarryingEnd {
        val at = standing() as? Standing.At ?: return NOWHERE
        // One that never stood on the default network stays where it is, whatever that is: there is no way back it could look for.
        return CarryingEnd(ice.routeMoves.toLong(), networkAt(at.address), Seat.Platform)
    }

    private fun beside(): List<SystemNetworkId> {
        val on = (standing() as? Standing.At)?.let { networkAt(it.address) } ?: SystemNetworkId.Unidentified
        return usable
            .filter { !ice.standsOn(listOf(it)) }
            .map { networkAt(it.address.ip) }
            .distinct()
            .filter { it != on }
    }

    private fun system(): NetworkState =
        when (val now = default) {
            DefaultNetwork.Untold -> NetworkState.Unknown
            DefaultNetwork.None -> NetworkState.Offline
            is DefaultNetwork.Is -> NetworkState.Routable(named(now.id, now.kind), InternetAccess.Observed.Confirmed)
        }

    private fun networkAt(address: IpAddress): SystemNetworkId {
        for (known in listOf(default, latest, former)) {
            if (known is DefaultNetwork.Is && known.carries(address)) return named(known.id, known.kind)
        }
        return when (val network = gatherer.networkOf(address)) {
            is AddressNetwork.Is -> named(network.id, UNNAMED)
            AddressNetwork.NotKnown -> named(NetworkId(address.toString()), UNNAMED)
        }
    }

    private val names = HashMap<NetworkId, SystemNetworkId.Link>()

    /** Only the default network's kind is told. One that was seen beside it before is called by its kind from then on: one that is not known may be a VPN. */
    private fun named(
        id: NetworkId,
        kind: NetworkKind,
    ): SystemNetworkId {
        val known = names[id]
        if (known != null && (kind == UNNAMED || kind == known.kind)) return known
        return SystemNetworkId.Link(kind, known?.handle ?: (names.size + 1L)).also { names[id] = it }
    }

    companion object {
        /** An offer costs the application an exchange over its signalling, so for a system that goes to and fro the next one waits. */
        val BY_OFFER = Turn.ByOffer(first = 1.seconds, longest = 30.seconds)

        /** The ways back are for a protocol that goes by itself; the time between two hints is that between two questions ([com.ditchoom.webrtc.ice.IceConfig]). */
        val PAUSES =
            RoutePauses(
                firstReturn = 1.seconds,
                longestReturn = 1.minutes,
                longestFirstReturn = 5.minutes,
                holdDown = 10.minutes,
                shortStop = 15.seconds,
                held = 15.seconds,
                hintsApart = 500.milliseconds,
            )

        /** The least time between two readings of the addresses while nothing comes: a phone whose Wi-Fi has died may name another network seconds later, or never. */
        val LOOK_AGAIN = 1.seconds

        val NOWHERE = CarryingEnd(0, SystemNetworkId.Unidentified, Seat.Platform)
        val UNNAMED = NetworkKind.Other("")
    }
}

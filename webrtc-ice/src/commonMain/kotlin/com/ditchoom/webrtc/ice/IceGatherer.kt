package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.EndCarried
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.after
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A local candidate and the ICE generation it belongs to, named by its ufrag (RFC 8838 section 3.1). [offer] is its plan's: how much
 * of the candidate may be signalled.
 */
@InternalIceApi
public class GatheredCandidate(
    public val candidate: IceCandidate,
    public val ufrag: Ufrag,
    public val offer: CandidateOffer = CandidateOffer.All,
)

/** Which gathering a plan was made for: a plan that comes back after another restart is for ends nobody wants any more. */
@InternalIceApi
@JvmInline
public value class GatheringRound internal constructor(
    private val ordinal: Int,
) {
    internal fun next(): GatheringRound = GatheringRound(ordinal + 1)

    /** Its number, or [last] when it is a later one. */
    internal fun upTo(last: Int): Int = ordinal.coerceAtMost(last)
}

/** What a gatherer tells its session, on the loop. */
@InternalIceApi
public interface GatheringSink {
    /** [gathered] was given to the agent and can be signalled. */
    public fun onGathered(gathered: GatheredCandidate)

    /** The generation of [ufrag] gets no candidate any more: its plan is carried out, and every server has answered or will not. */
    public fun onGathered(ufrag: Ufrag)

    public fun onNotice(notice: IceGatheringNotice)

    /** A socket opens at [address] now, which the system refused before, and the newest generation can tell nobody of it any more ([IceGatherer.lacks]). */
    public fun onOpensTooLate(address: IpAddress)

    /** A TURN server will not relay to a peer. */
    public fun onRelayRefusal(refusal: TurnPermissionRefusal)

    /** Runs [command] between two turns: ends are added and removed only there. */
    public fun later(command: LoopCommand)
}

/**
 * Gathers a session's local candidates, as the lowest layer of its stack: the machine the host drives. Above it is [ice].
 *
 * It opens an end per planned address, asks STUN servers through a [ReflexiveMachine], puts a [TurnMachine] with an end of its own
 * under ICE for each relay, and gives the agent every candidate that comes of it. Ends belong to an ICE generation. A [restart]
 * proposes one beside the current one, and [rollback] closes the ends it got; once the agent has put it in the current one's place, the
 * outgoing generation's stay open for as long as data rides them (RFC 8445 section 9).
 *
 * What the host's addresses become is told to it by [hostHas]. An address that comes gets an end in the newest generation, and its candidates go to the
 * peer at once, as long as that generation [isOpen]. After that no candidate may be told in it, and [lacks] says that a restart would bring one.
 * An address at which no socket opens yet is tried again for five seconds, because a system lists one before it can be used.
 *
 * Everything is called on the loop; the functions that take a host, between two turns.
 */
@InternalIceApi
public class IceGatherer(
    private val network: LoopNetwork,
    private val ice: IceMachine,
    private val factory: BufferFactory,
    private val sink: GatheringSink,
    private val fragmentation: EndFragmentation,
    space: Duration = IceConfig.PROPOSED_TA,
    private val secondRoute: SecondRoute = SecondRoute.None,
) : DatagramMachine {
    /** Passes everything to [next]; what lets a layer below ICE come and go while the ones around it stay. */
    private class Step(
        var next: DatagramMachine,
    ) : DatagramMachine {
        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = next.onReady(peer, on, info, now)

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = next.onDatagram(d, now)

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = next.onCut(from, on, now)

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = next.onPeerRefused(peer, on, why, now)

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
            now: Nanos,
        ) = next.onLinkLost(on, why, now)

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake = next.onFlush(out, now)
    }

    private sealed interface RelayStage {
        data object Asked : RelayStage

        class Given(
            val relayed: TransportAddress,
        ) : RelayStage

        /** Told to the session already; nothing more comes of it. */
        data object Gone : RelayStage

        /** Handed back to the server, and the time until which its answer is waited for starts at the next flush. */
        data object HandedBack : RelayStage

        /** Its end closes when the server has answered, and at [until] whatever the server did. */
        class Returning(
            val until: Nanos,
        ) : RelayStage
    }

    private class Relay(
        val local: TransportAddress,
        val server: TransportAddress,
        val step: Step,
        val turn: TurnMachine,
        val offer: CandidateOffer,
    ) {
        var stage: RelayStage = RelayStage.Asked
        var refusalsTold = 0
    }

    /** Whether a generation may still get an end. */
    private enum class Supply { PlanAwaited, ServersAwaited, PlanCarriedOut, NothingLeftTold }

    /** Whether the session knows that a generation has all its candidates. */
    private enum class EndOfCandidates { NotYet, Told }

    /** The system has no socket at [address] yet. It is asked again at [due], and [left] times after that. */
    private class Awaited(
        val address: TransportAddress,
        val due: Nanos,
        val left: Int,
    )

    /** [server] was asked which address the network gives [local]. */
    private data class Asked(
        val local: TransportAddress,
        val server: TransportAddress,
    )

    private class Generation(
        val round: GatheringRound,
        val ufrag: Ufrag,
    ) {
        val tag: CandidateGeneration get() = CandidateGeneration.Tagged(ufrag)
        val hosts = ArrayList<TransportAddress>()

        /** Where a server that is found later is asked for a relay from. */
        val besides = ArrayList<TransportAddress>()
        val relays = ArrayList<Relay>()
        val lost = HashSet<TransportAddress>()

        /** What was tried and may open yet. */
        val awaited = ArrayList<Awaited>()

        /** What STUN servers have not answered yet. */
        val asking = HashSet<Asked>()
        var end = EndOfCandidates.NotYet
        var supply = Supply.PlanAwaited

        /** What its plan named and what came since, whether an end could be opened there or not. What has gone is not in it. */
        val tried = HashSet<IpAddress>()

        /** The servers its ends ask, for those that come later. */
        val stunServers = ArrayList<TransportAddress>()
        val turnServers = ArrayList<TurnServer>()
        var offer: CandidateOffer = CandidateOffer.All
        var newAddresses: NewAddresses = NewAddresses.ByRestart

        /** How many addresses have got an end after its plan. */
        var joined = 0
        private val seenOfFamily = HashMap<UByte, Int>()

        /** Candidates of one family on several ends get distinct preferences (RFC 8445 section 5.1.2.2). */
        fun nextPreference(ip: IpAddress): Int {
            val index = seenOfFamily.getOrElse(ip.family) { 0 }
            seenOfFamily[ip.family] = index + 1
            return CandidatePreferencePolicy.Default.localPreference(ip, index, round)
        }
    }

    private sealed interface Outgoing {
        data object None : Outgoing

        /** Data still rides this generation's ends. */
        class Kept(
            val generation: Generation,
        ) : Outgoing
    }

    /** The generation of a restart the peer has not answered yet. */
    private sealed interface Proposed {
        data object None : Proposed

        class Made(
            val generation: Generation,
        ) : Proposed
    }

    private val reflexive = ReflexiveMachine(ice, factory, space = space)
    private val bottom = Step(reflexive)
    private var current = Generation(GatheringRound(0), ice.localCredentials.ufrag)
    private var proposed: Proposed = Proposed.None
    private var outgoing: Outgoing = Outgoing.None

    /** Generations the data has left, whose ends stay open while the peer may send to them ([IceMachine.mayBeSentTo]). */
    private val draining = ArrayList<Generation>()

    /** Generations nothing rides any more, until their ends are closed between two turns. */
    private val leaving = ArrayList<Generation>()
    private val returning = ArrayList<Relay>()
    private val preferences = HashMap<PeerKey, Int>()

    /** The network each open end sends by. */
    private val homes = HashMap<PeerKey, EndHome>()

    /** What was heard of the host's networks when [held] was made ([LoopNetwork.heard]). */
    private var heard: Any = network.heard

    /** Ends that may not be sent from now ([EndHome.mayStand]). They stay open: a VPN that goes again leaves them as they were. */
    private val held = HashSet<PeerKey>()
    private val holding = HoldingOutlet()

    private fun weighEnds() {
        val now = network.heard
        if (now === heard) return
        heard = now
        held.clear()
        for ((end, home) in homes) if (!home.mayStand()) held += end
    }

    /** What is written for an end that is [held] is as good as lost on the way: every layer above has its own answer to that. */
    private inner class HoldingOutlet : DatagramOutlet {
        lateinit var below: DatagramOutlet
        private var on: PeerKey = PeerKey.Unknown

        override fun buffer(on: PeerKey): WriteBuffer {
            this.on = on
            return below.buffer(on)
        }

        override fun cut(
            to: PeerKey,
            with: SendOptions,
        ): Put = if (on in held) Put.Taken else below.cut(to, with)

        override fun put(
            to: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            with: SendOptions,
        ): Put = if (on in held) Put.Taken else below.put(to, on, payload, with)

        override fun carries(end: PeerKey): EndCarried = below.carries(end)

        override fun maxPayload(
            to: PeerKey,
            on: PeerKey,
        ): PayloadLimit = below.maxPayload(to, on)

        override fun pathEpoch(on: PeerKey): PathEpoch = below.pathEpoch(on)
    }

    /** Ends that are about to be opened again on the network that has their address now: ICE keeps them meanwhile. */
    private val rehoming = HashSet<PeerKey>()

    /** The one server each relay's own end speaks to. */
    private val relayServers = HashMap<PeerKey, PeerKey>()

    /** What a plan asked for now is for: the newest generation. */
    public val round: GatheringRound get() = gathering().last().round

    private var lastRound = GatheringRound(0)

    init {
        // Where a peer is that a relay hears, it is in the relay's network and not at an end of ours.
        ice.tell { end, peer, by -> if (generations().any { end in it.hosts }) network.routes.shown(peer, by) }
        network.routes.begins(current.ufrag)
    }

    /** Whether [end] is open: a host end, or a relay the server still keeps for this session. */
    public fun holds(end: TransportAddress): Boolean = generations().any { it.holds(end) }

    private fun Generation.holds(end: TransportAddress): Boolean = end in hosts || relays.any { it.gives(end) }

    private fun Relay.gives(end: TransportAddress): Boolean = (stage as? RelayStage.Given)?.relayed == end

    /** The generations that may still get candidates, the newest last. */
    private fun gathering(): List<Generation> =
        when (val p = proposed) {
            Proposed.None -> listOf(current)
            is Proposed.Made -> listOf(current, p.generation)
        }

    private fun generations(): List<Generation> =
        when (val o = outgoing) {
            Outgoing.None -> gathering() + leaving + draining
            is Outgoing.Kept -> gathering() + leaving + draining + o.generation
        }

    // ------------------------------------------------------------------------------------------------ between turns

    /** Nothing more comes for [asked]: its last server is found, or the policy could not make a plan. */
    public fun gatherNoMore(asked: GatheringRound) {
        val generation = gathering().firstOrNull { it.round == asked } ?: return
        if (generation.supply == Supply.PlanAwaited || generation.supply == Supply.ServersAwaited) generation.supply = Supply.PlanCarriedOut
    }

    /** The generation [asked] belongs to, or null when it is gone or has its plan. */
    private fun awaiting(asked: GatheringRound): Generation? =
        gathering().firstOrNull { it.round == asked && it.supply == Supply.PlanAwaited }

    /** Tells ICE, once per generation, when no end is open and none can come. */
    private fun tellWhenNothingIsLeft() {
        for (g in gathering()) tellWhenNothingIsLeft(g)
    }

    private fun tellWhenComplete(g: Generation) {
        if (g.end == EndOfCandidates.Told || g.supply == Supply.PlanAwaited || g.supply == Supply.ServersAwaited) return
        // On a host that is on no network gathering has not begun: the first one that comes is what the peer waits for.
        if (watch != Watch.Nobody &&
            g.hosts.isEmpty() &&
            g.relays.isEmpty() &&
            g.newAddresses is NewAddresses.GetAnEnd &&
            mayTell(g)
        ) {
            return
        }
        if (g.awaited.isNotEmpty() && mayTell(g)) return
        if (g.asking.any { it.local !in g.lost } || g.relays.any { it.stage == RelayStage.Asked }) return
        g.end = EndOfCandidates.Told
        sink.onGathered(g.ufrag)
    }

    private fun tellWhenNothingIsLeft(g: Generation) {
        if (g.supply != Supply.PlanCarriedOut || g.awaited.isNotEmpty() || g.hosts.any { it !in g.lost }) return
        if (g.relays.any { it.turn.state != TurnState.Released && it.turn.state !is TurnState.Failed }) return
        g.supply = Supply.NothingLeftTold
        ice.noLocalEnds(g.tag)
    }

    /** Whether the plan of the newest generation is carried out and one of [addresses] was not tried in it. */
    public fun missed(addresses: Set<IpAddress>): Boolean {
        val newest = gathering().last()
        return newest.supply != Supply.PlanAwaited && addresses.any { it !in newest.tried }
    }

    // ------------------------------------------------------------------------------------------------ the host's addresses

    /** Whether anybody tells what the host's addresses become. */
    private enum class Watch {
        Nobody,

        /** Somebody will, and has told nothing yet. */
        Begun,
        Kept,
    }

    private var watch = Watch.Nobody

    /** What the host has, as it was told or read last. */
    private var interfaces: List<LocalInterface> = emptyList()

    /** Which network has [address]. */
    public fun networkOf(address: IpAddress): AddressNetwork = network.networkOf(address, interfaces)

    /** The host's addresses that a candidate can stand on, as they were told last. */
    private var present: Set<IpAddress> = emptySet()

    /** Those that were [present] once and are no more. One that nobody ever named is not among them: a monitor of the application's may not know it. */
    private val departed = HashSet<IpAddress>()

    /** Those of [present] that came after the plan of the newest generation, and that it has not tried. */
    private val newcomers = LinkedHashSet<IpAddress>()

    /** [hostHas] will be told what the host has, from now on. */
    public fun watchBegins() {
        if (watch == Watch.Nobody) watch = Watch.Begun
    }

    /** [hostHas] is told nothing more: nobody waits for an address that comes. */
    public fun watchEnds() {
        watch = Watch.Nobody
    }

    /**
     * The host has [has] now, and nothing else a candidate can stand on. The ones that came get an end in the newest generation if that [isOpen]. The ones that went take their
     * ends and candidates with them; not the end that carries the data and not the last one there is, because the system's word is a hint, and whether
     * the peer still answers there is for the checks to say.
     */
    public fun hostHas(
        has: List<LocalInterface>,
        host: DatagramHost,
        now: Nanos,
    ) {
        interfaces = has
        val addresses = has.mapTo(LinkedHashSet()) { it.address.ip }
        val gone = present - addresses
        val newest = gathering().last()
        // A policy that wants to be asked has been, for the addresses there were at the beginning.
        val known = watch != Watch.Kept && newest.supply != Supply.PlanAwaited && newest.newAddresses !is NewAddresses.GetAnEnd
        watch = Watch.Kept
        if (!known) for (ip in addresses) if (ip !in present) newcomers += ip
        present = addresses
        departed += gone
        departed -= addresses
        newcomers.removeAll(gone)
        join(host)
        for (generation in gathering()) {
            generation.awaited.removeAll { it.address.ip in gone }
            leave(generation, host, now)
            // One whose end stays is still known when it comes back.
            generation.tried.removeAll { ip ->
                ip in gone &&
                    generation.hosts.none { it.ip == ip } &&
                    generation.relays.none { it.local.ip == ip }
            }
        }
        departed.retainAll { ip -> gathering().any { g -> g.hosts.any { it.ip == ip } || g.relays.any { it.local.ip == ip } } }
        ice.applyCommands(now) // whoever asks next what the agent stands on gets the answer for these
    }

    /** The newest generation is to move the data to [addresses], if it has an end there: they come first from now on ([IceEvent.Prefer]). */
    public fun prefer(addresses: Set<IpAddress>) {
        val newest = gathering().last()
        if (newest.hosts.any { it.ip in addresses } || newest.relays.any { it.local.ip in addresses }) ice.prefer(addresses, newest.tag)
    }

    /**
     * Whether the newest generation may still tell the peer of candidates: not after its end-of-candidates (RFC 8838 section 13: "an agent MUST NOT
     * trickle any new candidates within this ICE session"), and not once a pair is nominated (the same section: "in all cases").
     */
    public val isOpen: Boolean
        get() {
            val newest = gathering().last()
            return newest.newAddresses is NewAddresses.GetAnEnd &&
                newest.end == EndOfCandidates.NotYet &&
                newest.joined < MOST_JOINED &&
                mayTell(newest)
        }

    /** Whether nothing is nominated yet among the pairs of [generation], and nothing has ended it. */
    private fun mayTell(generation: Generation): Boolean =
        if (generation === current) {
            !ice.isCurrentNominated && ice.currentState !is IceConnectionState.Failed
        } else {
            true // the peer has not answered it
        }

    /** Whether the host has an address the newest generation does not know of and cannot tell the peer any more: only a restart brings its candidates. */
    public fun lacks(): Boolean {
        val newest = gathering().last()
        if (newest.supply == Supply.PlanAwaited) return false
        dropTried(newest)
        return newcomers.isNotEmpty() && !isOpen
    }

    private fun dropTried(generation: Generation) {
        newcomers.removeAll(generation.tried)
        when (val how = generation.newAddresses) {
            NewAddresses.NotUsed -> newcomers.clear()
            NewAddresses.ByRestart -> Unit
            is NewAddresses.GetAnEnd -> newcomers.removeAll { !how.isWanted(it) }
        }
    }

    /** Gives the [newcomers] an end each in the newest generation. */
    private fun join(host: DatagramHost) {
        val generation = gathering().last()
        val how = generation.newAddresses as? NewAddresses.GetAnEnd ?: return
        if (generation.supply == Supply.PlanAwaited) return
        dropTried(generation)
        if (newcomers.isEmpty()) return
        while (newcomers.isNotEmpty() && isOpen) {
            val ip = newcomers.first()
            newcomers -= ip
            generation.joined++
            if (generation.supply == Supply.NothingLeftTold) generation.supply = Supply.PlanCarriedOut
            openAt(TransportAddress(ip, how.port), generation, generation.stunServers, generation.turnServers, host)
        }
        relink()
    }

    private enum class Retry { NotNow, Begun }

    private var retry = Retry.NotNow

    /** Every flush asks this. */
    private fun awaitsAny(): Boolean =
        current.awaited.isNotEmpty() ||
            when (val p = proposed) {
                Proposed.None -> false
                is Proposed.Made -> p.generation.awaited.isNotEmpty()
            }

    /** Has what is due among the [Generation.awaited] tried again, between two turns. Answers when the next one is. */
    private fun retryWhenDue(now: Nanos): DatagramWake {
        if (retry == Retry.Begun || !awaitsAny()) return DatagramWake.Idle
        var wake = DatagramWake.Idle
        for (g in gathering()) for (each in g.awaited) wake = wake.earlier(DatagramWake.at(each.due))
        if (gathering().none { g -> g.awaited.any { it.due.raw <= now.raw } }) return wake
        retry = Retry.Begun
        sink.later { host, at ->
            retry = Retry.NotNow
            for (g in gathering()) {
                val due = g.awaited.filter { it.due.raw <= at.raw }
                g.awaited.removeAll(due)
                for (each in due) tryAgain(each, g, host)
            }
            relink()
        }
        return DatagramWake.Idle
    }

    private fun tryAgain(
        awaited: Awaited,
        generation: Generation,
        host: DatagramHost,
    ) {
        if (generation.end == EndOfCandidates.NotYet && mayTell(generation)) {
            openAt(awaited.address, generation, generation.stunServers, generation.turnServers, host, awaited.left)
        } else if (watch != Watch.Nobody && generation === gathering().last()) {
            // Only a restart can tell of it, and it is worth one when a socket opens there.
            when (val opened = network.open(awaited.address, fragmentation)) {
                is EndOpened.None -> refused(awaited.address, opened, generation, awaited.left)
                is EndOpened.Opened -> {
                    opened.link.close()
                    generation.tried -= awaited.address.ip
                    newcomers += awaited.address.ip
                    sink.onOpensTooLate(awaited.address.ip)
                }
            }
        }
    }

    /** Closes the ends of [generation] on addresses the host has no more ([hostHas]). */
    private fun leave(
        generation: Generation,
        host: DatagramHost,
        now: Nanos,
    ) {
        val carrying = (ice.carrier as? DataCarrier.Riding)?.path?.fromBase
        val hosts = generation.hosts.filter { it.ip in departed && it != carrying }
        val relays = generation.relays.filter { it.local.ip in departed && (carrying == null || !it.gives(carrying)) }
        if (hosts.isEmpty() && relays.isEmpty()) return
        if (hosts.size == generation.hosts.size && relays.size == generation.relays.size) return
        generation.hosts.removeAll(hosts)
        generation.besides.removeAll { it.ip in departed }
        generation.asking.removeAll { it.local in hosts }
        generation.lost.removeAll(hosts)
        generation.relays.removeAll(relays)
        for (local in hosts) {
            if (generations().any { local in it.hosts }) continue
            reflexive.onLinkLost(local.toPeerKey(), DatagramRefusal.LinkRefusal.Closed, now)
            closeLink(local, host, now)
        }
        for (relay in relays) {
            (relay.stage as? RelayStage.Given)?.let { ice.onLinkLost(it.relayed.toPeerKey(), DatagramRefusal.LinkRefusal.Closed, now) }
            if (handBack(relay)) returning += relay else close(relay, host, now)
        }
        relink()
    }

    // ------------------------------------------------------------------------------------------------ a plan

    /**
     * Opens what [plan] names, unless the generation it was made for ([asked]) is gone. Ends on [preferred] addresses come first, and get a head start
     * where there is one ([IceEvent.Prefer]).
     */
    public fun gather(
        plan: GatherPlan,
        asked: GatheringRound,
        host: DatagramHost,
        preferred: Set<IpAddress> = emptySet(),
    ) {
        val generation = awaiting(asked) ?: return
        generation.offer = plan.offer
        generation.newAddresses = plan.newAddresses
        if (watch != Watch.Kept) interfaces = plan.interfaces
        generation.stunServers += plan.stunServers
        generation.turnServers += plan.turnServers
        for (address in plan.hosts.sortedBy { it.ip !in preferred }) openAt(address, generation, plan.stunServers, plan.turnServers, host)
        generation.supply =
            when (plan.later) {
                LaterServers.None -> Supply.PlanCarriedOut
                is LaterServers.LookedUp -> Supply.ServersAwaited
            }
        if (generation === gathering().last()) prefer(preferred)
        relink()
        if (generation.round == GatheringRound(0) && plan.newAddresses !is NewAddresses.GetAnEnd) newcomers.clear()
        join(host)
    }

    /**
     * Opens what [generation] has at [address]: an end that asks [stunServers], and a relay for each of [turnServers]. When nothing opens there yet, it is
     * tried again, [left] times at most.
     */
    private fun openAt(
        address: TransportAddress,
        generation: Generation,
        stunServers: List<TransportAddress>,
        turnServers: List<TurnServer>,
        host: DatagramHost,
        left: Int = TRIES,
    ) {
        generation.tried += address.ip
        when (generation.offer) {
            CandidateOffer.RelayedOnly -> openRelays(generation, address, turnServers, host, left)
            CandidateOffer.All -> {
                // A port that is shared is the same for every generation, and so is the end on it.
                val local = if (generations().any { address in it.hosts }) address else openEnd(address, generation, host, left) ?: return
                generation.hosts += local
                generation.besides += local
                val preference = generation.nextPreference(local.ip)
                preferences[local.toPeerKey()] = preference
                give(generation, IceCandidate.host(local, localPreference = preference), generation.offer)
                for (stun in stunServers) ask(generation, local, stun)
                for (server in turnServers) openRelay(generation, local, server, generation.offer, host)
            }
        }
    }

    /**
     * A relay from [address] for each of [servers], where nothing but relays is told. While no socket opens there it is as if the address were not there yet:
     * the servers that are found meanwhile are asked with the others.
     */
    private fun openRelays(
        generation: Generation,
        address: TransportAddress,
        servers: List<TurnServer>,
        host: DatagramHost,
        left: Int,
    ) {
        if (generation.awaited.any { it.address.ip == address.ip }) return
        if (address !in generation.besides) generation.besides += address
        for (server in servers) {
            val isFirst = generation.relays.none { it.local.ip == address.ip }
            openRelay(generation, address, server, generation.offer, host, if (isFirst) left else 0)
            if (generation.awaited.any { it.address.ip == address.ip }) {
                generation.besides -= address
                return
            }
        }
    }

    /** One of the [GatherPlan.later] servers of the plan for [asked] is found: it is asked from the ends that are still open. */
    public fun gatherFrom(
        server: FoundServer,
        offer: CandidateOffer,
        asked: GatheringRound,
        host: DatagramHost,
    ) {
        val generation = gathering().firstOrNull { it.round == asked && it.supply == Supply.ServersAwaited } ?: return
        if (generation === current && ice.neededEnds() is NeededEnds.Only) return // it has settled on a pair without it
        when (server) {
            is FoundServer.Stun -> generation.stunServers += server.address
            is FoundServer.Turn -> generation.turnServers += server.server
        }
        when (server) {
            is FoundServer.Stun ->
                when (offer) {
                    CandidateOffer.All -> for (local in generation.hosts) {
                        if (local !in
                            generation.lost
                        ) {
                            ask(generation, local, server.address)
                        }
                    }
                    CandidateOffer.RelayedOnly -> Unit
                }
            is FoundServer.Turn -> {
                for (beside in generation.besides.toList()) {
                    when (offer) {
                        CandidateOffer.All -> openRelay(generation, beside, server.server, offer, host)
                        CandidateOffer.RelayedOnly -> openRelays(generation, beside, listOf(server.server), host, TRIES)
                    }
                }
                relink()
            }
        }
    }

    private fun ask(
        generation: Generation,
        local: TransportAddress,
        stun: TransportAddress,
    ) {
        if (stun.ip.family != local.ip.family) return
        val question = Asked(local, stun)
        val underWay = gathering().any { question in it.asking }
        generation.asking += question
        if (!underWay) reflexive.ask(local.toPeerKey(), stun.toPeerKey())
    }

    private fun openEnd(
        address: TransportAddress,
        generation: Generation,
        host: DatagramHost,
        left: Int,
    ): TransportAddress? =
        when (val opened = network.open(address, fragmentation)) {
            is EndOpened.Opened -> {
                host.add(opened.local.toPeerKey(), opened.link)
                homes[opened.local.toPeerKey()] = opened.home
                opened.local
            }
            is EndOpened.None -> {
                refused(address, opened, generation, left)
                null
            }
        }

    private fun refused(
        address: TransportAddress,
        why: EndOpened.None,
        generation: Generation,
        left: Int,
    ) {
        if (why.mayPass && left > 0) {
            generation.awaited += Awaited(address, network.now().after(TRY_EVERY), left - 1)
        } else {
            sink.onNotice(IceGatheringNotice.AddressUnusable(address, why.refusal))
        }
    }

    /**
     * A system lists an address while it still looks whether another host has it, and says of it meanwhile what it says of one it does not have (IPv6: RFC 4862
     * section 5.4; Windows does so for IPv4 too). Every other refusal is about the port, the family or a permission, and time changes none of them.
     */
    private val EndOpened.None.mayPass: Boolean
        get() = this is EndOpened.Refused && why == DatagramRefusal.Address.Unavailable

    private fun openRelay(
        generation: Generation,
        beside: TransportAddress,
        server: TurnServer,
        offer: CandidateOffer,
        host: DatagramHost,
        left: Int = 0,
    ) {
        if (server.address.ip.family != beside.ip.family) return
        val local = openEnd(TransportAddress(beside.ip, 0u), generation, host, left) ?: return
        val step = Step(reflexive)
        val turn = TurnMachine(step, local.toPeerKey(), server.address.toPeerKey(), server.username, server.password, factory)
        turn.allocate()
        relayServers[local.toPeerKey()] = server.address.toPeerKey()
        generation.relays += Relay(local, server.address, step, turn, offer)
    }

    /**
     * Proposes [generation] ([IceMachine.restart]); it gathers beside the current one. A proposal before it that the peer has not
     * answered goes with its ends.
     */
    public fun restart(
        host: DatagramHost,
        now: Nanos,
        generation: IceGeneration = ice.drawGeneration(),
    ): IceCredentials {
        withdraw(host, now)
        lastRound = lastRound.next()
        newcomers.clear() // its plan is asked for after this, and knows them
        network.routes.begins(generation.credentials.ufrag)
        proposed = Proposed.Made(Generation(lastRound, generation.credentials.ufrag))
        return ice.restart(now, generation)
    }

    /** Withdraws the generation a [restart] proposed, with its ends and its plan. The others were never touched. */
    public fun rollback(
        host: DatagramHost,
        now: Nanos,
    ): IceCredentials {
        withdraw(host, now)
        return ice.rollbackRestart(now)
    }

    private fun withdraw(
        host: DatagramHost,
        now: Nanos,
    ) {
        ice.applyCommands(now)
        settleAdoption()
        val withdrawn = proposed as? Proposed.Made ?: return
        proposed = Proposed.None
        discard(withdrawn.generation, host, now)
    }

    /** Follows the agent: the proposed generation has become the current one when the agent's newest one is no longer a proposal. */
    private fun settleAdoption() {
        val made = proposed as? Proposed.Made ?: return
        if (ice.hasProposal) return
        val before = listOf(current) + listOfNotNull((outgoing as? Outgoing.Kept)?.generation)
        current = made.generation
        proposed = Proposed.None
        // At most one of them carries data; the other never nominated, or has been replaced since.
        val carrying = before.firstOrNull { it.carriesData() }
        outgoing = if (carrying == null) Outgoing.None else Outgoing.Kept(carrying)
        for (gone in before) if (gone !== carrying) draining += gone
    }

    private fun Generation.carriesData(): Boolean = ice.isInUse(ufrag)

    /** Closes the host end [local], unless another generation has it as well. */
    private fun closeEnd(
        local: TransportAddress,
        host: DatagramHost,
        now: Nanos,
    ) {
        if (generations().none { local in it.hosts }) closeLink(local, host, now)
    }

    private fun closeLink(
        local: TransportAddress,
        host: DatagramHost,
        now: Nanos,
    ) {
        homes.remove(local.toPeerKey())
        held.remove(local.toPeerKey())
        preferences.remove(local.toPeerKey())
        host.remove(local.toPeerKey(), now)
    }

    /**
     * [end]'s own socket says that it reaches nobody. When another network has its address now, it is opened again there, on the same port: to the peer it
     * is the end it was. The word of the socket is asked for, and what the system says of its networks does not close an end by itself.
     */
    private fun rehomeLater(end: PeerKey): Boolean {
        if (homes[end]?.hasLostTheAddress() != true) return false
        if (rehoming.add(end)) sink.later { host, now -> rehome(end, host, now) }
        return true
    }

    private fun rehome(
        end: PeerKey,
        host: DatagramHost,
        now: Nanos,
    ) {
        if (end !in homes) {
            rehoming -= end
            return
        }
        host.remove(end, now)
        rehoming -= end
        when (val opened = network.open(end.toTransportAddress(), fragmentation)) {
            is EndOpened.Opened -> {
                host.add(end, opened.link)
                homes[end] = opened.home
                ice.hintNetworkBetter()
            }
            is EndOpened.None -> {
                homes.remove(end)
                sink.onNotice(IceGatheringNotice.AddressUnusable(end.toTransportAddress(), opened.refusal))
                onLinkLost(end, DatagramRefusal.LinkRefusal.Closed, now)
            }
        }
    }

    private fun discardLater(generation: Generation) {
        leaving += generation
        sink.later { host, at ->
            leaving -= generation
            discard(generation, host, at)
        }
    }

    /** Hands every relay back to its server; [isOver] when all have been answered or given up. */
    public fun beginClose() {
        for (g in generations()) {
            g.awaited.clear()
            val given = g.relays.filter { handBack(it) }
            g.relays.removeAll(given)
            returning += given
        }
    }

    public val isOver: Boolean get() = returning.all { it.stage == RelayStage.Gone }

    /**
     * Closes the host ends of a session that has said goodbye to its peer; only relays on their way back to their servers keep an end.
     */
    public fun closeHosts(
        host: DatagramHost,
        now: Nanos,
    ) {
        for (g in generations()) {
            val hosts = g.hosts.toList()
            g.hosts.clear()
            for (local in hosts) closeEnd(local, host, now)
        }
    }

    private val Relay.settled: Boolean get() = turn.state == TurnState.Released || turn.state is TurnState.Failed

    /** Whether the server has something to be told, now or when it answers the request it has already. */
    private fun handBack(relay: Relay): Boolean {
        val state = relay.turn.state
        relay.turn.release()
        if (state !is TurnState.Allocated && state != TurnState.Allocating) return false
        relay.stage = RelayStage.HandedBack
        return true
    }

    private fun discard(
        generation: Generation,
        host: DatagramHost,
        now: Nanos,
    ) {
        network.routes.ends(generation.ufrag)
        val hosts = generation.hosts.toList()
        val relays = generation.relays.toList()
        generation.hosts.clear()
        generation.relays.clear()
        for (local in hosts) closeEnd(local, host, now)
        for (relay in relays) if (handBack(relay)) returning += relay else close(relay, host, now)
        relink()
    }

    private fun close(
        relay: Relay,
        host: DatagramHost,
        now: Nanos,
    ) {
        relay.stage = RelayStage.Gone
        relayServers.remove(relay.local.toPeerKey())
        closeLink(relay.local, host, now)
        relay.turn.free()
    }

    /** Puts the relays of both generations, and those on their way out, one under the other below the reflexive layer. */
    private fun relink() {
        var below = bottom
        for (relay in generations().flatMap { it.relays } + returning) {
            below.next = relay.turn
            below = relay.step
        }
        below.next = reflexive
    }

    /** Gives every layer's memory back. Call once, after the host stopped calling. */
    public fun release() {
        for (relay in generations().flatMap { it.relays } + returning) relay.turn.free()
        reflexive.release()
        ice.release()
    }

    // ------------------------------------------------------------------------------------------------ turns

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ): Unit = bottom.onReady(peer, on, info, now)

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        // A relay's end is no way to this session but through its server: whoever else writes to it gets nothing and learns nothing.
        val server = relayServers[d.on]
        if (server != null && server != d.from) return
        bottom.onDatagram(d, now)
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ): Unit = bottom.onCut(from, on, now)

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        // Android says either of a datagram for which its network has no route.
        val noWay = why is DatagramRefusal.PeerRefusal.Unreachable.NoRoute || why == DatagramRefusal.PeerRefusal.NotPermitted
        if (noWay && !carriesDataTo(on, somebodyBeside = peer)) rehomeLater(on)
        bottom.onPeerRefused(peer, on, why, now)
    }

    /** Whether the data goes over [end] to another address than [somebodyBeside], of which a refusal of that one says nothing. */
    private fun carriesDataTo(
        end: PeerKey,
        somebodyBeside: PeerKey,
    ): Boolean {
        val path = (ice.carrier as? DataCarrier.Riding)?.path ?: return false
        return path.fromBase.toPeerKey() == end && path.to.toPeerKey() != somebodyBeside
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (on in rehoming || rehomeLater(on)) return
        val end = on.toTransportAddress()
        for (g in generations()) if (end in g.hosts) g.lost += end
        bottom.onLinkLost(on, why, now)
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        weighEnds()
        val outlet = if (held.isEmpty()) out else holding.also { it.below = out }
        val wake = bottom.onFlush(outlet, now)
        val settled = settle(now)
        val retried = retryWhenDue(now)
        val asked = askPermissions()
        for (g in gathering()) tellWhenComplete(g)
        tellWhenNothingIsLeft()
        return if (ice.hasCommands || asked) DatagramWake.at(now) else wake.earlier(settled).earlier(retried)
    }

    /** Has our relays let the peer in at every address it named, before anything is sent there. Whether there is a request to send. */
    private fun askPermissions(): Boolean {
        var asked = false
        for (pair in ice.takeNewRelayPairs()) {
            val relay = gathering().firstNotNullOfOrNull { g -> g.relays.firstOrNull { it.gives(pair.local.base) } } ?: continue
            if (relay.turn.permit(pair.remote.address.toPeerKey())) asked = true
        }
        return asked
    }

    /** Turns what the layers below ICE learned in this flush into candidates and notices. */
    private fun settle(now: Nanos): DatagramWake {
        settleAdoption()
        if (reflexive.hasAnswers) reflexive.drain(::onAnswer)
        for (generation in gathering()) for (relay in generation.relays) onRelay(relay, generation)
        val kept = outgoing
        if (kept is Outgoing.Kept) {
            for (relay in kept.generation.relays) onRelay(relay, kept.generation)
            if (!kept.generation.carriesData()) {
                outgoing = Outgoing.None
                draining += kept.generation
            }
        }
        drain()
        if (freeing == Freeing.NotNow && unused().any()) {
            freeing = Freeing.Begun
            sink.later { host, at ->
                freeing = Freeing.NotNow
                freeUnused(host, at)
            }
        }
        return settleReturning(now)
    }

    private fun Generation.mayBeSentTo(): Boolean =
        hosts.any(ice::mayBeSentTo) ||
            relays.any { relay -> (relay.stage as? RelayStage.Given)?.let { ice.mayBeSentTo(it.relayed) } == true }

    /** The agent's own deadline brings the flush in which an end is needed no more. */
    private fun drain() {
        if (draining.isEmpty()) return
        val done = draining.filter { !it.mayBeSentTo() }
        draining.removeAll(done)
        for (generation in done) discardLater(generation)
    }

    private enum class Freeing { NotNow, Begun }

    private var freeing = Freeing.NotNow

    private class Unused(
        val hosts: List<TransportAddress>,
        val relays: List<Relay>,
        val needed: Set<TransportAddress>,
    ) {
        fun any(): Boolean = hosts.isNotEmpty() || relays.isNotEmpty()
    }

    /** What the agent has no use for any more, once it has settled on a pair. */
    private fun unused(): Unused {
        val needed = ice.neededEnds() as? NeededEnds.Only ?: return NOTHING_UNUSED
        return Unused(
            hosts = current.hosts.filter { it !in needed.bases },
            relays = current.relays.filter { relay -> needed.bases.none { relay.gives(it) } },
            needed = needed.bases,
        )
    }

    /**
     * Closes the ends beside the one that carries the session, and hands their relays back (RFC 8445 section 8.3), except that of the pair which [secondRoute]
     * keeps ready. A restart opens them anew.
     */
    private fun freeUnused(
        host: DatagramHost,
        now: Nanos,
    ) {
        if (!unused().any()) return
        chooseSecond(now)
        val unused = unused()
        if (!unused.any()) return
        current.hosts.removeAll(unused.hosts)
        current.asking.removeAll { it.local in unused.hosts }
        current.relays.removeAll(unused.relays)
        ice.localEndsFreed(unused.needed + current.hosts + current.relays.mapNotNull { (it.stage as? RelayStage.Given)?.relayed })
        for (local in unused.hosts) closeEnd(local, host, now)
        for (relay in unused.relays) if (handBack(relay)) returning += relay else close(relay, host, now)
        relink()
    }

    private var secondOn: SecondOn = SecondOn.Any

    private fun mayKeepAt(address: IpAddress): Boolean =
        when (val on = secondOn) {
            SecondOn.Any -> true
            is SecondOn.Only -> address in on.addresses
        }

    /** A second way that stands elsewhere is given up, and closed after this turn. */
    public fun keepSecondOn(on: SecondOn) {
        secondOn = on
        val end = ice.secondEnd
        if (end is SecondEnd.At && !mayKeepAt(end.address)) ice.dropSecond()
    }

    /** How far a pair is from the one in use: what makes one network die leaves another one alone. */
    private enum class Apart { SameNetwork, NotKnown, OtherNetwork }

    private fun apart(
        one: IpAddress,
        other: IpAddress,
    ): Apart {
        val here = networkOf(one) as? AddressNetwork.Is ?: return Apart.NotKnown
        val there = networkOf(other) as? AddressNetwork.Is ?: return Apart.NotKnown
        return if (here.id == there.id) Apart.SameNetwork else Apart.OtherNetwork
    }

    /**
     * The pair to keep ready beside the one in use: on another network before all else, then one that has answered, then one to the peer's end that is in use,
     * which the peer keeps open for its own sake.
     */
    private fun chooseSecond(now: Nanos) {
        if (secondRoute == SecondRoute.None || ice.hasSecond) return
        val used = (ice.path as? IcePath.Nominated)?.pair ?: return
        val open = current.hosts + current.relays.mapNotNull { (it.stage as? RelayStage.Given)?.relayed }
        ice
            .mayBeSecond(now)
            .filter { it.pair.local.base in open && mayKeepAt(it.pair.local.localSocket.ip) }
            .maxWithOrNull(
                compareBy<SecondChoice>(
                    { apart(used.local.localSocket.ip, it.pair.local.localSocket.ip) },
                    { it is SecondChoice.Answers },
                    { it.pair.local !is IceCandidate.Relayed },
                    { it.pair.remote.address == used.remote.address },
                    { it.pair.local.priority },
                ),
            )?.let { ice.keepSecond(it.pair, now) }
    }

    /** Closes the relays that are back at their server, or whose time is up. Answers when the next one's is. */
    private fun settleReturning(now: Nanos): DatagramWake {
        var wake = DatagramWake.Idle
        var done = false
        for (relay in returning) {
            if (relay.stage == RelayStage.HandedBack) relay.stage = RelayStage.Returning(now.after(RETURN_LIMIT))
            val stage = relay.stage as? RelayStage.Returning ?: continue
            if (relay.settled || now.raw >= stage.until.raw) {
                relay.stage = RelayStage.Gone
                done = true
            } else {
                wake = wake.earlier(DatagramWake.at(stage.until))
            }
        }
        if (done) {
            sink.later { host, at ->
                val gone = returning.filter { it.stage == RelayStage.Gone }
                returning.removeAll(gone)
                relink()
                for (relay in gone) close(relay, host, at)
            }
        }
        return wake
    }

    private fun onAnswer(answer: ReflexiveAnswer) {
        val local = answer.local.toTransportAddress()
        val server = answer.server.toTransportAddress()
        when (answer) {
            is ReflexiveAnswer.Mapped ->
                if (answer.isTranslated) {
                    for (generation in gathering()) {
                        if (generation.asking.removeAll { it.local == local } && mayTell(generation)) {
                            give(generation, serverReflexive(answer.mapped, local, server), CandidateOffer.All)
                        }
                    }
                } else {
                    // Seen from there as it is: a second name for the host candidate (RFC 8445 section 5.1.3). Another server may be further out.
                    answered(Asked(local, server))
                }
            is ReflexiveAnswer.Missing ->
                if (answered(Asked(local, server))) sink.onNotice(IceGatheringNotice.ReflexiveUnavailable(local, server, answer.why))
        }
    }

    /** Whether a generation still waited for it. */
    private fun answered(question: Asked): Boolean {
        val waited = gathering().filter { question in it.asking }
        for (generation in waited) generation.asking -= question
        return waited.isNotEmpty()
    }

    private fun onRelay(
        relay: Relay,
        generation: Generation,
    ) {
        val refusals = relay.turn.refusals
        while (relay.refusalsTold < refusals.size) sink.onRelayRefusal(refusals[relay.refusalsTold++])
        val state = relay.turn.state
        val stage = relay.stage
        if (stage == RelayStage.Asked && state is TurnState.Allocated) {
            relay.stage = RelayStage.Given(state.relayed)
            if (generation in gathering() && mayTell(generation)) give(generation, relayed(state.relayed, relay, generation), relay.offer)
        } else if (state is TurnState.Failed && (stage == RelayStage.Asked || stage is RelayStage.Given)) {
            relay.stage = RelayStage.Gone
            sink.onNotice(IceGatheringNotice.RelayUnavailable(relay.local, relay.server, state.why))
        }
    }

    private fun give(
        generation: Generation,
        candidate: IceCandidate,
        offer: CandidateOffer,
    ) {
        ice.addLocalCandidate(candidate, generation.tag)
        sink.onGathered(GatheredCandidate(candidate, generation.ufrag, offer))
    }

    private fun serverReflexive(
        mapped: TransportAddress,
        base: TransportAddress,
        server: TransportAddress,
    ) = IceCandidate.ServerReflexive(
        address = mapped,
        base = base,
        component = ComponentId.Rtp,
        transport = IceTransport.Udp,
        foundation = Foundation.of(CandidateType.ServerReflexive, base.ip(), server.ip(), IceTransport.Udp),
        // Its preference is its base's (RFC 8445 section 5.1.2.2).
        priority =
            IceCandidate.computePriority(CandidateType.ServerReflexive, ComponentId.Rtp, preferences.getValue(base.toPeerKey())),
        relatedAddress = base,
    )

    private fun relayed(
        address: TransportAddress,
        relay: Relay,
        generation: Generation,
    ) = IceCandidate.Relayed(
        address = address,
        component = ComponentId.Rtp,
        transport = IceTransport.Udp,
        foundation = Foundation.of(CandidateType.Relayed, address.ip(), relay.server.ip(), IceTransport.Udp),
        priority = IceCandidate.computePriority(CandidateType.Relayed, ComponentId.Rtp, generation.nextPreference(address.ip)),
        relatedAddress = relay.local,
    )

    private companion object {
        val NOTHING_UNUSED = Unused(emptyList(), emptyList(), emptySet())

        /** How long an end is kept for a server's last answer: three transmissions of a request (RFC 8489 section 6.2.1). */
        val RETURN_LIMIT: Duration = 2.seconds

        /**
         * How many addresses get an end in one generation after its plan. The peer keeps every candidate it was told until the next restart, and is told of
         * none that went (RFC 8838 has no word for that), so a network that comes and goes takes one by one of the hundred it may keep. The
         * next ones wait for a restart, and those have pauses between them.
         */
        const val MOST_JOINED = 16

        /**
         * An address that the system has and lets nobody use yet is tried again so often, for five seconds. Linux looks for one to two seconds
         * (measured: 1.8), macOS as long, and Windows three for IPv4.
         */
        val TRY_EVERY: Duration = 500.milliseconds
        const val TRIES = 10
    }
}

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.after
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.jvm.JvmInline
import kotlin.time.Duration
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

        /** What STUN servers have not answered yet. */
        val asking = HashSet<Asked>()
        var end = EndOfCandidates.NotYet
        var supply = Supply.PlanAwaited

        /** What its plan named, whether an end could be opened there or not. */
        val tried = HashSet<IpAddress>()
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
        if (g.asking.any { it.local !in g.lost } || g.relays.any { it.stage == RelayStage.Asked }) return
        g.end = EndOfCandidates.Told
        sink.onGathered(g.ufrag)
    }

    private fun tellWhenNothingIsLeft(g: Generation) {
        if (g.supply != Supply.PlanCarriedOut || g.hosts.any { it !in g.lost }) return
        if (g.relays.any { it.turn.state != TurnState.Released && it.turn.state !is TurnState.Failed }) return
        g.supply = Supply.NothingLeftTold
        ice.noLocalEnds(g.tag)
    }

    /** Whether the plan of the newest generation is carried out and did not name one of [addresses], which came too late for it. */
    public fun missed(addresses: Set<IpAddress>): Boolean {
        val newest = gathering().last()
        return newest.supply != Supply.PlanAwaited && addresses.any { it !in newest.tried }
    }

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
        for (address in plan.hosts.sortedBy { it.ip !in preferred }) {
            generation.tried += address.ip
            when (plan.offer) {
                CandidateOffer.RelayedOnly -> {
                    generation.besides += address
                    for (server in plan.turnServers) openRelay(generation, address, server, plan.offer, host)
                }
                CandidateOffer.All -> {
                    // A port that is shared is the same for every generation, and so is the end on it.
                    val local = if (generations().any { address in it.hosts }) address else openEnd(address, host) ?: continue
                    generation.hosts += local
                    generation.besides += local
                    val preference = generation.nextPreference(local.ip)
                    preferences[local.toPeerKey()] = preference
                    give(generation, IceCandidate.host(local, localPreference = preference), plan.offer)
                    for (stun in plan.stunServers) ask(generation, local, stun)
                    for (server in plan.turnServers) openRelay(generation, local, server, plan.offer, host)
                }
            }
        }
        generation.supply =
            when (plan.later) {
                LaterServers.None -> Supply.PlanCarriedOut
                is LaterServers.LookedUp -> Supply.ServersAwaited
            }
        if (generation.hosts.any { it.ip in preferred } ||
            generation.relays.any { it.local.ip in preferred }
        ) {
            ice.prefer(preferred, generation.tag)
        }
        relink()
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
                for (beside in generation.besides) openRelay(generation, beside, server.server, offer, host)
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
        host: DatagramHost,
    ): TransportAddress? =
        when (val opened = network.open(address, fragmentation)) {
            is EndOpened.Opened -> {
                host.add(opened.local.toPeerKey(), opened.link)
                homes[opened.local.toPeerKey()] = opened.home
                opened.local
            }
            is EndOpened.None -> {
                sink.onNotice(IceGatheringNotice.AddressUnusable(address, opened.refusal))
                null
            }
        }

    private fun openRelay(
        generation: Generation,
        beside: TransportAddress,
        server: TurnServer,
        offer: CandidateOffer,
        host: DatagramHost,
    ) {
        if (server.address.ip.family != beside.ip.family) return
        val local = openEnd(TransportAddress(beside.ip, 0u), host) ?: return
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
        val wake = bottom.onFlush(out, now)
        val settled = settle(now)
        val asked = askPermissions()
        for (g in gathering()) tellWhenComplete(g)
        tellWhenNothingIsLeft()
        return if (ice.hasCommands || asked) DatagramWake.at(now) else wake.earlier(settled)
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
        val kept: Set<TransportAddress>,
    ) {
        fun any(): Boolean = hosts.isNotEmpty() || relays.isNotEmpty()
    }

    /** What the agent has no use for any more, once it has settled on a pair. */
    private fun unused(): Unused {
        val needed = ice.neededEnds() as? NeededEnds.Only ?: return NOTHING_UNUSED
        return Unused(
            hosts = current.hosts.filter { it !in needed.bases },
            relays = current.relays.filter { relay -> needed.bases.none { relay.gives(it) } },
            kept = needed.bases,
        )
    }

    /**
     * Closes the ends beside the one that carries the session, and hands their relays back (RFC 8445 section 8.3). A host with many addresses has as
     * many sockets for each session until then. A restart opens them anew.
     */
    private fun freeUnused(
        host: DatagramHost,
        now: Nanos,
    ) {
        val unused = unused()
        if (!unused.any()) return
        ice.localEndsFreed(unused.kept)
        current.hosts.removeAll(unused.hosts)
        current.asking.removeAll { it.local in unused.hosts }
        current.relays.removeAll(unused.relays)
        for (local in unused.hosts) closeEnd(local, host, now)
        for (relay in unused.relays) if (handBack(relay)) returning += relay else close(relay, host, now)
        relink()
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
                        if (generation.asking.removeAll { it.local == local }) {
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
            if (generation in gathering()) give(generation, relayed(state.relayed, relay, generation), relay.offer)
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
    }
}

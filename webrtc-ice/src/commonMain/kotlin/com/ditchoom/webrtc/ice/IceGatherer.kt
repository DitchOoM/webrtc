package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.PeerKey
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
}

/** What a gatherer tells its session, on the loop. */
@InternalIceApi
public interface GatheringSink {
    /** [gathered] was given to the agent and can be signalled. */
    public fun onGathered(gathered: GatheredCandidate)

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
 * under ICE for each relay, and gives the agent every candidate that comes of it. Ends belong to an ICE generation: after a
 * [restart] the outgoing generation's stay open, because data still rides them, until the new one nominates (RFC 8445 section 9).
 *
 * Everything is called on the loop; the functions that take a host, between two turns.
 */
@InternalIceApi
public class IceGatherer(
    private val network: LoopNetwork,
    private val ice: IceMachine,
    private val factory: BufferFactory,
    private val sink: GatheringSink,
) : DatagramMachine {
    /** Passes everything to [next]; what lets a layer below ICE come and go while the ones around it stay. */
    private class Step(
        var next: DatagramMachine,
    ) : DatagramMachine {
        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: Ecn,
            now: Nanos,
        ) = next.onDatagram(from, on, payload, mark, now)

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = next.onPeerRefused(peer, on, why, now)

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal,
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
    private enum class Supply { PlanAwaited, PlanCarriedOut, NothingLeftTold }

    private class Generation {
        val hosts = ArrayList<TransportAddress>()
        val relays = ArrayList<Relay>()
        val lost = HashSet<TransportAddress>()
        var supply = Supply.PlanAwaited
    }

    private sealed interface Outgoing {
        data object None : Outgoing

        /** Data still rides this generation's ends. */
        class Kept(
            val generation: Generation,
        ) : Outgoing
    }

    private val reflexive = ReflexiveMachine(ice, factory)
    private val bottom = Step(reflexive)
    private var current = Generation()
    private var outgoing: Outgoing = Outgoing.None
    private val returning = ArrayList<Relay>()
    private val preferences = HashMap<PeerKey, Int>()

    /** The one server each relay's own end speaks to. */
    private val relayServers = HashMap<PeerKey, PeerKey>()
    private val interfacesSeen = HashMap<UByte, Int>()

    /** What a plan asked for now is for. */
    public var round: GatheringRound = GatheringRound(0)
        private set

    /** Whether [end] is open: a host end, or a relay the server still keeps for this session. */
    public fun holds(end: TransportAddress): Boolean = generations().any { g -> end in g.hosts || g.relays.any { it.gives(end) } }

    private fun Relay.gives(end: TransportAddress): Boolean = (stage as? RelayStage.Given)?.relayed == end

    private fun generations(): List<Generation> =
        when (val o = outgoing) {
            Outgoing.None -> listOf(current)
            is Outgoing.Kept -> listOf(current, o.generation)
        }

    // ------------------------------------------------------------------------------------------------ between turns

    /** There is no plan for [asked]: the policy could not make one. */
    public fun gatherNothing(asked: GatheringRound) {
        if (asked == round && current.supply == Supply.PlanAwaited) current.supply = Supply.PlanCarriedOut
    }

    /** Tells ICE, once per generation, when no end is open and none can come. */
    private fun tellWhenNothingIsLeft() {
        val g = current
        if (g.supply != Supply.PlanCarriedOut || g.hosts.any { it !in g.lost }) return
        if (g.relays.any { it.turn.state != TurnState.Released && it.turn.state !is TurnState.Failed }) return
        g.supply = Supply.NothingLeftTold
        ice.noLocalEnds()
    }

    /** Opens what [plan] names, unless another restart overtook the plan made for [asked]. */
    public fun gather(
        plan: GatherPlan,
        asked: GatheringRound,
        host: DatagramHost,
    ) {
        if (asked != round) return
        for (address in plan.hosts) {
            when (plan.offer) {
                CandidateOffer.RelayedOnly -> openRelays(address, plan, host)
                CandidateOffer.All -> {
                    val local = openEnd(address, host) ?: continue
                    current.hosts += local
                    val preference = nextPreference(local.ip)
                    preferences[local.toPeerKey()] = preference
                    give(IceCandidate.host(local, localPreference = preference), plan.offer)
                    val stun = plan.stunServers.firstOrNull { it.ip.family == local.ip.family }
                    if (stun != null) reflexive.ask(local.toPeerKey(), stun.toPeerKey())
                    openRelays(local, plan, host)
                }
            }
        }
        current.supply = Supply.PlanCarriedOut
        relink()
    }

    private fun openEnd(
        address: TransportAddress,
        host: DatagramHost,
    ): TransportAddress? =
        when (val opened = network.open(address)) {
            is EndOpened.Opened -> {
                host.add(opened.local.toPeerKey(), opened.link)
                opened.local
            }
            is EndOpened.Refused -> {
                sink.onNotice(IceGatheringNotice.AddressUnusable(address, opened.why))
                null
            }
        }

    private fun openRelays(
        beside: TransportAddress,
        plan: GatherPlan,
        host: DatagramHost,
    ) {
        for (server in plan.turnServers) if (server.address.ip.family == beside.ip.family) openRelay(beside, server, plan.offer, host)
    }

    private fun openRelay(
        beside: TransportAddress,
        server: TurnServer,
        offer: CandidateOffer,
        host: DatagramHost,
    ) {
        val local = openEnd(TransportAddress(beside.ip, 0u), host) ?: return
        val step = Step(reflexive)
        val turn = TurnMachine(step, local.toPeerKey(), server.address.toPeerKey(), server.username, server.password, factory)
        turn.allocate()
        relayServers[local.toPeerKey()] = server.address.toPeerKey()
        current.relays += Relay(local, server.address, step, turn, offer)
    }

    /** Begins a new generation: [IceMachine.restart], with this generation's ends kept until the new one nominates. */
    public fun restart(
        host: DatagramHost,
        now: Nanos,
    ): IceCredentials {
        when (outgoing) {
            Outgoing.None -> outgoing = Outgoing.Kept(current)
            // The generation in between never nominated, so nothing rides it.
            is Outgoing.Kept -> discard(current, host, now)
        }
        current = Generation()
        round = round.next()
        return ice.restart(now)
    }

    /**
     * Abandons the generation a [restart] began; the one it was to replace is current again. An outgoing generation that never
     * nominated is not brought back (the agent kept nothing of it), and then the new one stays.
     */
    public fun rollback(
        host: DatagramHost,
        now: Nanos,
    ): IceCredentials {
        val kept = (outgoing as? Outgoing.Kept)?.generation ?: return ice.localCredentials
        val before = ice.localCredentials
        val credentials = ice.rollbackRestart(now)
        if (credentials == before) return credentials
        val abandoned = current
        outgoing = Outgoing.None
        current = kept
        round = round.next()
        discard(abandoned, host, now)
        return credentials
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
            for (local in hosts) host.remove(local.toPeerKey(), now)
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
        val hosts = generation.hosts.toList()
        val relays = generation.relays.toList()
        generation.hosts.clear()
        generation.relays.clear()
        for (local in hosts) host.remove(local.toPeerKey(), now)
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
        host.remove(relay.local.toPeerKey(), now)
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

    override fun onDatagram(
        from: PeerKey,
        on: PeerKey,
        payload: ReadBuffer,
        mark: Ecn,
        now: Nanos,
    ) {
        // A relay's end is no way to this session but through its server: whoever else writes to it gets nothing and learns nothing.
        val server = relayServers[on]
        if (server != null && server != from) return
        bottom.onDatagram(from, on, payload, mark, now)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) = bottom.onPeerRefused(peer, on, why, now)

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal,
        now: Nanos,
    ) {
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
        tellWhenNothingIsLeft()
        return if (ice.hasCommands) DatagramWake.at(now) else wake.earlier(settled)
    }

    /** Turns what the layers below ICE learned in this flush into candidates and notices. */
    private fun settle(now: Nanos): DatagramWake {
        if (reflexive.hasAnswers) reflexive.drain(::onAnswer)
        for (relay in current.relays) onRelay(relay)
        val kept = outgoing
        if (kept is Outgoing.Kept) {
            for (relay in kept.generation.relays) onRelay(relay)
            if (ice.path is IcePath.Nominated) {
                outgoing = Outgoing.None
                sink.later { host, now -> discard(kept.generation, host, now) }
            }
        }
        return settleReturning(now)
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
        if (local !in current.hosts) return
        when (answer) {
            // Seen from outside as it is: no translation on the way, and a second name for the host candidate (RFC 8445 section 5.1.3).
            is ReflexiveAnswer.Mapped -> if (answer.mapped != local) give(serverReflexive(answer.mapped, local, server), CandidateOffer.All)
            is ReflexiveAnswer.Missing -> sink.onNotice(IceGatheringNotice.ReflexiveUnavailable(local, server, answer.why))
        }
    }

    private fun onRelay(relay: Relay) {
        val refusals = relay.turn.refusals
        while (relay.refusalsTold < refusals.size) sink.onRelayRefusal(refusals[relay.refusalsTold++])
        val state = relay.turn.state
        val stage = relay.stage
        if (stage == RelayStage.Asked && state is TurnState.Allocated) {
            relay.stage = RelayStage.Given(state.relayed)
            if (relay in current.relays) give(relayed(state.relayed, relay), relay.offer)
        } else if (state is TurnState.Failed && (stage == RelayStage.Asked || stage is RelayStage.Given)) {
            relay.stage = RelayStage.Gone
            sink.onNotice(IceGatheringNotice.RelayUnavailable(relay.local, relay.server, state.why))
        }
    }

    private fun give(
        candidate: IceCandidate,
        offer: CandidateOffer,
    ) {
        ice.addLocalCandidate(candidate)
        sink.onGathered(GatheredCandidate(candidate, ice.localCredentials.ufrag, offer))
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
    ) = IceCandidate.Relayed(
        address = address,
        component = ComponentId.Rtp,
        transport = IceTransport.Udp,
        foundation = Foundation.of(CandidateType.Relayed, address.ip(), relay.server.ip(), IceTransport.Udp),
        priority = IceCandidate.computePriority(CandidateType.Relayed, ComponentId.Rtp, nextPreference(address.ip)),
        relatedAddress = relay.local,
    )

    /** Candidates of one family on several ends get distinct preferences (RFC 8445 section 5.1.2.2). */
    private fun nextPreference(ip: IpAddress): Int {
        val index = interfacesSeen.getOrElse(ip.family) { 0 }
        interfacesSeen[ip.family] = index + 1
        return CandidatePreferencePolicy.Default.localPreference(ip, index)
    }

    private companion object {
        /** How long an end is kept for a server's last answer: three transmissions of a request (RFC 8489 section 6.2.1). */
        val RETURN_LIMIT: Duration = 2.seconds
    }
}

@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.EndCarried
import com.ditchoom.io.datagram.PassingLayer
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.toInstant
import com.ditchoom.webrtc.stun.toNanos
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * An ICE agent (RFC 8445 with trickle, RFC 8838, and consent freshness, RFC 7675) as a socket [DatagramMachine] over a set of
 * local ends: one link per local candidate base, all added to one `DatagramHost`. The agent is the unchanged sans-io [IceAgent];
 * this machine only moves bytes between it and the host:
 *
 * - STUN datagrams (first byte 0 to 3, RFC 7983) go to the agent with the end they arrived on; what the agent sends leaves from
 *   the end it names.
 * - Every other datagram from an address the peer has shown to be its own (a check that carries our password came from there, or an answer
 *   with its own, in this generation or in the one a restart keeps; RFC 8445 section 12) goes to [upper], as a datagram from [upperPeer] to
 *   [upperLocal]: two fixed names, so a point-to-point machine above (DTLS) never sees an address change. Which local end and which remote address it really
 *   came from is kept for the call in [arrivedOn] and [arrivedFrom]; the layer above is never denied it.
 * - [upper] writes through an outlet that sends over whatever pair carries data now: the first one that answered a check of ours, and the
 *   nominated one from then on (RFC 8445 section 12.1). It is flushed only while there is one. Its [DatagramOutlet.pathEpoch] moves when the selected pair changes and when the
 *   link under the selected end changes its own, so a layer above that sized datagrams or timed round trips over the old route
 *   starts again (RFC 8261 section 6.1 for SCTP, RFC 9147 section 4 for DTLS PMTU).
 *
 * - [upper] is told once that its path is ready: before the first datagram it is given or the first flush, whichever comes first. What the links
 *   say of themselves is kept from it, because the pair that carries its data changes; it reads what it needs from the outlet.
 * - Data may overtake the first check from its address. A datagram from an address nothing vouches for yet, signalled or not, waits for that
 *   check, up to [WAIT] and in a bounded room, and is then delivered in its turn; without the check it is dropped.
 *
 * **Signals are hints.** A refusal the network reported for the selected pair ([onPeerRefused]) and every [PathSign] only bring
 * a check of the pair forward. Nothing ends a connection but the agent's own judgement: the consent
 * timeout, a failed checklist, or the application's close. A local end that is closed is no signal but a fact ([onLinkLost]).
 *
 * [upper] is never told of a lost link here: another pair or a restart carries it on. Whoever gives the session up tells it.
 *
 * Commands ([addLocalCandidate] and the rest) are the application's side and are called between turns of the host, never from
 * inside one; each is applied before the next check is read, or at the next flush. [drain] hands the agent's state changes to the application.
 */
@InternalIceApi
public class IceMachine(
    private val agent: IceAgent,
    upper: DatagramMachine,
    private val upperLocal: PeerKey,
    private val upperPeer: PeerKey,
    /** Told the round trip of the pair in use each time a check has measured it, before anything that arrived with it. */
    private val onRoundTrip: (Duration) -> Unit = {},
    /** Told once when nothing has come over the pair in use although it was asked again and again ([Questions.silentFrom]), and the host has another address. */
    private val onStranded: () -> Unit = {},
    /** The same when no other address is known, and again with the questions that follow, whatever is known: whoever can read the addresses may find one. */
    private val onSilent: () -> Unit = {},
) : PassingLayer(upper) {
    private var roundTrip: RoundTrip = RoundTrip.NotMeasured

    private val commands = ArrayDeque<IceEvent>()
    private val transmits = ArrayDeque<IceOutput.Transmit>()
    private val notices = ArrayDeque<IceOutput>()
    private val outlet = SelectedPairOutlet()

    /** Where the pair carrying data is now; [IcePath.Unnominated] before the first nomination. */
    public var path: IcePath = IcePath.Unnominated
        private set

    /** Where data goes now, which is a pair before [path] is one ([IceAgent.carrier]). */
    public val carrier: DataCarrier get() = agent.carrier()

    /** Whether the pair in use is one of the generation of [ufrag]. */
    internal fun isInUse(ufrag: Ufrag): Boolean = agent.isInUse(ufrag)

    /** [shown] is told each time the peer has shown where it is, first the end of ours it was heard at. */
    internal fun tell(shown: (TransportAddress, TransportAddress, ShownBy) -> Unit) {
        agent.shown = shown
    }

    /** The agent's connection state. */
    public val state: IceConnectionState get() = agent.state

    /** What [state] would be without the restart that is proposed. */
    public val currentState: IceConnectionState get() = agent.currentState

    /** The credentials of the agent's newest generation, for the signaling that carries them to the peer. */
    public val localCredentials: IceCredentials get() = agent.localCredentials

    internal fun takeNewRelayPairs(): List<CandidatePair> = agent.takeNewRelayPairs()

    internal fun drawGeneration(): IceGeneration = agent.drawGeneration()

    /** Whether a [restart] waits for the peer's credentials. */
    public val hasProposal: Boolean get() = agent.hasProposal

    /** How many times the pair under [upper] changed, or the link under it changed its own route. */
    public val routeMoves: Int get() = outlet.moves

    /** The local end the datagram being handed to [upper] arrived on; [PeerKey.Unknown] outside that call. */
    public var arrivedOn: PeerKey = PeerKey.Unknown
        private set

    /** The remote address of the datagram being handed to [upper]; [PeerKey.Unknown] outside that call. */
    public var arrivedFrom: PeerKey = PeerKey.Unknown
        private set

    private var selected: Selected = Selected.None

    /** [generation] is the one of ours that gathered it; untagged means the newest. */
    public fun addLocalCandidate(
        candidate: IceCandidate,
        generation: CandidateGeneration = CandidateGeneration.Untagged,
    ) {
        commands.addLast(IceEvent.AddLocalCandidate(candidate, generation))
    }

    public fun addRemoteCandidate(
        candidate: IceCandidate,
        generation: CandidateGeneration = CandidateGeneration.Untagged,
    ) {
        commands.addLast(IceEvent.AddRemoteCandidate(candidate, generation))
    }

    /** [ta] is the check interval the peer's description proposes. */
    public fun setRemoteCredentials(
        credentials: IceCredentials,
        ta: Duration = IceConfig.UNSAID_TA,
    ) {
        commands.addLast(IceEvent.SetRemoteCredentials(credentials, ta))
    }

    /**
     * Proposes an ICE restart to [generation] (RFC 8445 section 9, [IceEvent.Restart]) and answers its credentials; the peer's
     * credentials, given next, make it the current one. Data goes on over the selected pair until the new generation nominates. Unlike
     * the other commands it is applied at once, after those given before it.
     */
    public fun restart(
        now: Nanos,
        generation: IceGeneration = agent.drawGeneration(),
    ): IceCredentials = applyNow(IceEvent.Restart(generation), now)

    /** Withdraws the generation a [restart] proposed and answers the credentials of the current one. */
    public fun rollbackRestart(now: Nanos): IceCredentials = applyNow(IceEvent.RollbackRestart, now)

    private fun applyNow(
        event: IceEvent,
        now: Nanos,
    ): IceCredentials {
        applyCommands(now)
        apply(agent.handle(event, now.toInstant()), now)
        return agent.localCredentials
    }

    /** Applies the commands given so far now, instead of at the next flush. */
    internal fun applyCommands(now: Nanos) {
        val instant = now.toInstant()
        while (commands.isNotEmpty()) apply(agent.handle(commands.removeFirst(), instant), now)
    }

    /** [generation] of ours has no local end and none is coming ([IceEvent.NoLocalEnds]). */
    public fun noLocalEnds(generation: CandidateGeneration = CandidateGeneration.Untagged) {
        commands.addLast(IceEvent.NoLocalEnds(generation))
    }

    /** See [IceAgent.neededEnds]. */
    public fun neededEnds(): NeededEnds = agent.neededEnds()

    /** The ends of the current generation whose base is not in [kept] are closed. */
    public fun localEndsFreed(kept: Set<TransportAddress>) {
        commands.addLast(IceEvent.LocalEndsFreed(kept))
    }

    /** Whether a command waits for the next flush. */
    public val hasCommands: Boolean get() = commands.isNotEmpty() || signs.isNotEmpty()

    /** Gives back what checks in flight hold. Call once, after the host stopped calling. */
    public fun release() {
        agent.close()
        while (transmits.isNotEmpty()) transmits.removeFirst().data.freeIfNeeded()
        while (unvouched.isNotEmpty()) unvouched.removeFirst().payload.freeIfNeeded()
    }

    /** See [IceAgent.standsOn]. */
    public fun standsOn(interfaces: List<LocalInterface>): Boolean = agent.standsOn(interfaces)

    /** See [IceAgent.isCurrentNominated]. */
    internal val isCurrentNominated: Boolean get() = agent.isCurrentNominated

    /** See [IceAgent.isSearching]. */
    public val isSearching: Boolean get() = agent.isSearching

    /** See [IceAgent.isOnItsWay]. */
    public val isOnItsWay: Boolean get() = agent.isOnItsWay

    /** See [IceAgent.mayBeSentTo]. */
    internal fun mayBeSentTo(end: TransportAddress): Boolean = agent.mayBeSentTo(end)

    /** Whether nothing has come over the pair in use although it was asked again and again, and another address is there. */
    public val isStranded: Boolean get() = (selected as? Selected.Pair)?.let { toldOf(it) is Told.OfAnotherAddress } == true

    /** Whether the pair in use owes an answer that is overdue. */
    public val isSilent: Boolean get() = agent.isSilent

    /** See [IceEvent.Prefer]. */
    public fun prefer(
        addresses: Set<IpAddress>,
        generation: CandidateGeneration = CandidateGeneration.Untagged,
    ) {
        commands.addLast(IceEvent.Prefer(addresses, generation))
    }

    /** Whom the silence of a pair was told. Only [toldOf] reads it from the pair, so that it is over with the silence. */
    private sealed interface Told {
        data object Nobody : Told

        /** Whoever can read the addresses is asked again, not before [askAt]. */
        sealed interface At : Told {
            val at: Nanos
            val askAt: Nanos get() = Nanos(at.raw + LOOK_AGAIN.inWholeNanoseconds)
        }

        /** No other address was known. */
        class OfNoOther(
            override val at: Nanos,
        ) : At

        /** There was another one, and a restart was asked for. */
        class OfAnotherAddress(
            override val at: Nanos,
        ) : At
    }

    /** What was told of the silence [pair] is in now: nothing when it answers, or when something has come over it since. */
    private fun toldOf(pair: Selected.Pair): Told {
        val told = pair.told
        return if (told is Told.At && agent.isSilent && told.at.raw > pair.heardAt.raw) told else Told.Nobody
    }

    private var usable: List<LocalInterface> = emptyList()

    /**
     * What the host has to stand on, when somebody watches that. With an address among them that the newest generation does not stand on, a pair in use
     * that has fallen silent is reported ([onStranded]). Without one that would help nobody.
     */
    public fun setUsable(interfaces: List<LocalInterface>) {
        usable = interfaces
    }

    /** What came since the last flush. Each kind counts once, however often it came. */
    private val signs = LinkedHashSet<PathSign>()

    /** The operating system or the application says the network changed: a hint, it only has the pair in use checked once more. */
    public fun hintNetworkChanged() {
        signs += PathSign.NetworkMoved
    }

    /** The system has a network again, or a better one. It has the pair in use checked at once if that owes an answer. */
    public fun hintNetworkBetter() {
        signs += PathSign.NetworkBetter
    }

    /** What [upper] sent was not acknowledged in time: the pair in use is asked at once, unless it is being asked already. */
    public fun dataUnanswered() {
        signs += PathSign.DataUnanswered
    }

    /** The application gives [upper] something to send. It has the pair in use checked at once if an answer is overdue. */
    public fun applicationSends() {
        if (agent.isSilent) signs += PathSign.AppSends
    }

    private fun applySigns(now: Nanos) {
        if (signs.isEmpty()) return
        val instant = now.toInstant()
        for (sign in signs) apply(agent.handle(IceEvent.Sign(sign), instant), now)
        signs.clear()
    }

    /** Hands the connection state changes and discarded candidates the agent reported since the last call to [sink], oldest first. */
    public fun drain(sink: (IceOutput) -> Unit) {
        while (notices.isNotEmpty()) sink(notices.removeFirst())
    }

    private fun apply(
        outputs: List<IceOutput>,
        now: Nanos,
    ) {
        val measured = agent.roundTrip
        if (measured !== roundTrip) {
            roundTrip = measured
            if (measured is RoundTrip.Measured) onRoundTrip(measured.time)
        }
        for (o in outputs) {
            when (o) {
                is IceOutput.Transmit -> transmits.addLast(o)
                is IceOutput.PathChanged -> {
                    path = o.path
                    notices.addLast(o)
                }
                else -> notices.addLast(o)
            }
        }
        follow(now)
    }

    /** Data goes where [IceAgent.carrier] says, from the next flush on. */
    private fun follow(now: Nanos) {
        val next =
            when (val carrier = agent.carrier()) {
                DataCarrier.None -> Selected.None
                is DataCarrier.Riding -> Selected.Pair(carrier.path.fromBase.toPeerKey(), carrier.path.to.toPeerKey(), now)
            }
        if (next == selected) return
        selected = next
        outlet.moved()
    }

    /** An end is known from its candidate ([addLocalCandidate]), and whether it reaches the peer from the checks. */
    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ): Unit = Unit

    private enum class Above { NotReady, Ready }

    private var above = Above.NotReady

    private fun tellReady(now: Nanos) {
        if (above == Above.Ready) return
        above = Above.Ready
        upper.onReady(upperPeer, upperLocal, LinkInfo.Nothing, now)
    }

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val payload = d.payload
        if (payload.remaining() == 0) return
        val pair = selected as? Selected.Pair
        val first = payload.get(payload.position()).toInt() and 0xFF
        if (pair != null && pair.carries(d.on, from)) {
            pair.heardAt = now
            // A check says who sent it, and the agent looks at that itself.
            if (first > STUN_LAST_FIRST_BYTE) {
                if (agent.isSilent) signs += PathSign.PeerHeard
                if (agent.awaitsPeer) agent.onPeerFollowed(now.toInstant())
            }
        }
        if (first <= STUN_LAST_FIRST_BYTE) {
            applyCommands(now) // an end of ours that was opened in this turn may have its first check already
            apply(
                agent.handle(IceEvent.DatagramReceived(d.on.toTransportAddress(), from.toTransportAddress(), payload), now.toInstant()),
                now,
            )
            deliverVouched(now)
        } else if (isPeers(from)) {
            pass(d, now)
        } else {
            wait(d, now)
        }
    }

    /**
     * Whether the peer is at [from] ([IceAgent.isPeerAddress]). Asked for every datagram, so the pair in use, which checks have verified, is
     * compared first, and that costs nothing.
     */
    private fun isPeers(from: PeerKey): Boolean = selected.isTo(from) || agent.isPeerAddress(from.toTransportAddress())

    private class Waiting(
        val datagram: Arrived,
        val since: Nanos,
        val payload: PlatformBuffer,
    )

    private val unvouched = ArrayDeque<Waiting>()

    /** Datagrams that wait for their address to be vouched for. */
    internal val waiting: Int get() = unvouched.size

    private fun wait(
        d: Arrived,
        now: Nanos,
    ) {
        val payload = d.payload
        forgetOld(now)
        if (unvouched.count { it.datagram.from == d.from } >= MOST_WAITING_PER_SOURCE) return
        if (unvouched.size >= MOST_WAITING && !makeRoomFor(d.from)) return
        val copy = agent.config.bufferFactory.allocate(payload.remaining().bytes)
        val at = payload.position()
        copy.write(payload)
        payload.position(at)
        copy.resetForRead()
        unvouched.addLast(Waiting(Arrived().apply { relay(d, d.from, d.on, copy) }, now, copy))
    }

    /** A place the peer has named is more likely its own than one nobody has: the oldest datagram from such a one gives way to it. */
    private fun makeRoomFor(from: PeerKey): Boolean {
        if (!agent.isSignaled(from.toTransportAddress())) return false
        val strangers = unvouched.indexOfFirst { !agent.isSignaled(it.datagram.from.toTransportAddress()) }
        if (strangers < 0) return false
        unvouched.removeAt(strangers).payload.freeIfNeeded()
        return true
    }

    private fun forgetOld(now: Nanos) {
        while (unvouched.isNotEmpty() && now.raw - unvouched.first().since.raw >= WAIT.inWholeNanoseconds) {
            unvouched.removeFirst().payload.freeIfNeeded()
        }
    }

    /** Delivers what waited, in the order it came, from every address that is the peer's by now. */
    private fun deliverVouched(now: Nanos) {
        if (unvouched.isEmpty()) return
        forgetOld(now)
        repeat(unvouched.size) {
            val w = unvouched.removeFirst()
            if (isPeers(w.datagram.from)) {
                try {
                    pass(w.datagram, now)
                } finally {
                    w.payload.freeIfNeeded()
                }
            } else {
                unvouched.addLast(w)
            }
        }
    }

    /** What the layer above is given: every datagram between the two names it knows, whichever pair carried it. */
    private val up = Arrived()

    private fun pass(
        d: Arrived,
        now: Nanos,
    ) {
        // Also before this side's own nomination completes: the layer above is told which local end and which remote address this
        // one came from ([arrivedOn], [arrivedFrom]).
        arrivedOn = d.on
        arrivedFrom = d.from
        up.relay(d, upperPeer, upperLocal, d.payload)
        tellReady(now)
        upper.onDatagram(up, now)
        arrivedOn = PeerKey.Unknown
        arrivedFrom = PeerKey.Unknown
    }

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) {
        if (above == Above.Ready && isPeers(from)) upper.onCut(upperPeer, upperLocal, now)
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        // A hint, never an end: the checks and the consent clock decide (RFC 7675 section 5.1). It only asks the agent to look
        // at the selected pair sooner.
        if (selected.carries(on, peer)) {
            (selected as? Selected.Pair)?.sends = Sends.Refused
            commands.addLast(IceEvent.PathHint)
            upper.onPeerRefused(upperPeer, upperLocal, why, now)
        }
        // Data goes before the nomination, so a pair that carries it may have a check on its way as well.
        if (why == DatagramRefusal.PeerRefusal.NotPermitted) {
            commands.addLast(IceEvent.CheckNotPermitted(on.toTransportAddress(), peer.toTransportAddress()))
        }
    }

    /**
     * Tells when the pair in use has become silent, and answers when to look again. As long as it is silent the addresses are to be read again: the one
     * a restart was asked for may be gone before that has found a pair. The questions the pair is asked wake the machine often enough for it, but a
     * restart that looks for its pair is not to wait for them.
     */
    private fun watchSilence(now: Nanos): DatagramWake {
        val pair = selected as? Selected.Pair ?: return DatagramWake.Idle
        if (!agent.isSilent) return DatagramWake.Idle
        // The agent's own deadlines wake the machine while there is more to ask.
        val silent = agent.silentFrom(pair.heardAt.toInstant()) as? IceAgent.Unanswered.Since ?: return DatagramWake.Idle
        if (now.toInstant() < silent.time) return DatagramWake.at(silent.time.toNanos())
        val told = toldOf(pair)
        if (told !is Told.OfAnotherAddress && usable.any { !agent.standsOn(listOf(it)) }) {
            pair.told = Told.OfAnotherAddress(now)
            onStranded()
        } else if (told !is Told.At || now.raw >= told.askAt.raw) {
            pair.told = if (told is Told.OfAnotherAddress) Told.OfAnotherAddress(now) else Told.OfNoOther(now)
            onSilent()
        }
        val again = (pair.told as? Told.At)?.askAt
        return if (again == null || !agent.isSearching) DatagramWake.Idle else DatagramWake.at(again)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        commands.addLast(IceEvent.LocalEndLost(on.toTransportAddress()))
        notices.addLast(IceOutput.LocalEndLost(on.toTransportAddress()))
    }

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        val instant = now.toInstant()
        applyCommands(now)
        noticeWorkingSends()
        applySigns(now)
        val due = agent.nextDeadline(instant)
        if (due != null && due <= instant) apply(agent.handle(IceEvent.TimerFired, instant), now)
        val lookAt = watchSilence(now)
        forgetOld(now)
        outlet.bind(out, now)
        var wake = DatagramWake.Idle
        if (selected is Selected.Pair) {
            outlet.observeLinkEpoch()
            tellReady(now)
            wake = upper.onFlush(outlet, now)
        }
        applySigns(now)
        // Every datagram is offered, whatever became of the ones before it: ends have room of their own (a full socket, a relay still
        // waiting for a permission), and checks need no order between them.
        repeat(transmits.size) {
            val t = transmits.removeFirst()
            if (out.put(t.to.toPeerKey(), t.fromBase.toPeerKey(), t.data) == Put.Full) {
                transmits.addLast(t)
            } else {
                t.data.freeIfNeeded() // "send it, then release it" (IceOutput.Transmit): put copied it into the host's block
            }
        }
        agent.nextDeadline(instant)?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
        wake = wake.earlier(lookAt)
        if ((selected as? Selected.Pair)?.sends == Sends.Tried) wake = wake.earlier(DatagramWake.at(now))
        unvouched.firstOrNull()?.let { wake = wake.earlier(DatagramWake.at(Nanos(it.since.raw + WAIT.inWholeNanoseconds))) }
        return wake
    }

    /** What the system does with [upper]'s datagrams. It says when it refuses one, and nothing when it takes it. */
    private enum class Sends { Taken, Refused, Tried }

    /** The host tells of a refusal before the flush that follows it, so what was [Sends.Tried] at the last one and is still was taken. */
    private fun noticeWorkingSends() {
        val pair = selected as? Selected.Pair ?: return
        if (pair.sends != Sends.Tried) return
        pair.sends = Sends.Taken
        signs += PathSign.SendWorks
    }

    /** The pair that carries [upper]'s datagrams: ends of the local host and the remote address, as socket keys. */
    private sealed interface Selected {
        fun isTo(remote: PeerKey): Boolean

        fun carries(
            local: PeerKey,
            remote: PeerKey,
        ): Boolean

        data object None : Selected {
            override fun isTo(remote: PeerKey): Boolean = false

            override fun carries(
                local: PeerKey,
                remote: PeerKey,
            ): Boolean = false
        }

        /** Equal to another when it is between the same ends. */
        data class Pair(
            val local: PeerKey,
            val remote: PeerKey,
        ) : Selected {
            constructor(local: PeerKey, remote: PeerKey, now: Nanos) : this(local, remote) {
                heardAt = now
            }

            /** See [toldOf]. */
            var told: Told = Told.Nobody

            var sends: Sends = Sends.Taken

            /** [put] is what the host answered to a datagram of the layer above. */
            fun offered(put: Put): Put {
                if (put != Put.Full && sends == Sends.Refused) sends = Sends.Tried
                return put
            }

            /** When anything came over it last. It is chosen because a check was answered. */
            var heardAt: Nanos = Nanos(0)

            override fun isTo(remote: PeerKey): Boolean = this.remote == remote

            override fun carries(
                local: PeerKey,
                remote: PeerKey,
            ): Boolean = this.local == local && this.remote == remote
        }
    }

    /** What [upper] writes through: its fixed names mean whatever pair is selected now. */
    private inner class SelectedPairOutlet : DatagramOutlet {
        private lateinit var below: DatagramOutlet
        private var seenLinkEpoch: PathEpoch = PathEpoch.First
        private var epoch: PathEpoch = PathEpoch.First
        var moves: Int = 0
            private set

        /** The path of [upper]'s peer is another one from here on. */
        fun moved() {
            moves++
            epoch = epoch.next()
        }

        fun bind(
            out: DatagramOutlet,
            @Suppress("UNUSED_PARAMETER") at: Nanos,
        ) {
            below = out
        }

        /** The selected end's own epoch moving (its link's route changed) is a route move for [upper] as well. */
        fun observeLinkEpoch() {
            val s = selected as? Selected.Pair ?: return
            val epoch = below.pathEpoch(s.local)
            if (epoch != seenLinkEpoch) {
                seenLinkEpoch = epoch
                moved()
            }
        }

        private fun pair(): Selected.Pair? = selected as? Selected.Pair

        override fun buffer(on: PeerKey): WriteBuffer = below.buffer(pair()?.local ?: PeerKey.Unknown)

        override fun cut(
            to: PeerKey,
            with: SendOptions,
        ): Put = pair()?.let { it.offered(below.cut(it.remote, with)) } ?: Put.Full

        override fun put(
            to: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            with: SendOptions,
        ): Put = pair()?.let { it.offered(below.put(it.remote, it.local, payload, with)) } ?: Put.Full

        override fun maxPayload(
            to: PeerKey,
            on: PeerKey,
        ): PayloadLimit = pair()?.let { below.maxPayload(it.remote, it.local) } ?: PayloadLimit.Unknown

        override fun pathEpoch(on: PeerKey): PathEpoch = epoch

        /** Its own end lives as long as the agent: a pair that lost its socket leaves no room for now, and another one may carry. */
        override fun carries(end: PeerKey): EndCarried = if (end == upperLocal) EndCarried.Yes else EndCarried.NoSuchEnd
    }

    internal companion object {
        /** RFC 7983 section 7: a first byte of 0 to 3 is STUN. */
        private const val STUN_LAST_FIRST_BYTE = 3

        /** The least time between two readings of the addresses while nothing comes: a phone whose Wi-Fi has died may name another network seconds later, or never. */
        private val LOOK_AGAIN = 1.seconds

        /** Long enough for a check that was lost once and comes again. */
        private val WAIT = 2.seconds

        /** A whole first flight of a handshake fits. */
        private const val MOST_WAITING_PER_SOURCE = 8
        internal const val MOST_WAITING = 16
    }
}

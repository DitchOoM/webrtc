@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeUInt
import com.ditchoom.buffer.writeULong
import com.ditchoom.buffer.writeUShort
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
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.SendOptions
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.EntropyRandom
import com.ditchoom.webrtc.stun.IpAddress
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.Stun
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.StunRetransmitPolicy
import com.ditchoom.webrtc.stun.StunTransaction
import com.ditchoom.webrtc.stun.StunTransactionEvent
import com.ditchoom.webrtc.stun.StunTransactionOutput
import com.ditchoom.webrtc.stun.TURN_FAMILY_IPV6
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.asErrorCode
import com.ditchoom.webrtc.stun.asLifetimeSeconds
import com.ditchoom.webrtc.stun.asText
import com.ditchoom.webrtc.stun.asXorMappedAddress
import com.ditchoom.webrtc.stun.longTermCredentialKey
import com.ditchoom.webrtc.stun.ofChannelNumber
import com.ditchoom.webrtc.stun.ofLifetime
import com.ditchoom.webrtc.stun.ofRequestedAddressFamily
import com.ditchoom.webrtc.stun.ofRequestedTransport
import com.ditchoom.webrtc.stun.toInstant
import com.ditchoom.webrtc.stun.toNanos
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/** Why a TURN allocation is not there. */
public sealed interface TurnFailure {
    /** The server answered the Allocate with [error] (after the long-term credential exchange). */
    public class Rejected(
        public val error: StunErrorCode,
    ) : TurnFailure {
        override fun toString(): String = "Rejected(${error.code} ${error.reason})"
    }

    /** Nothing answered the Allocate after every retransmission. */
    public data object NoResponse : TurnFailure

    /** An answer that is not a TURN answer: no relayed address, or a challenge that cannot be used. */
    public data object MalformedResponse : TurnFailure

    /** A Refresh the server answered with an error: the allocation is gone (RFC 8656 section 8). */
    public class Gone(
        public val error: StunErrorCode,
    ) : TurnFailure {
        override fun toString(): String = "Gone(${error.code} ${error.reason})"
    }

    /** The local end the allocation used is gone. */
    public data object LinkLost : TurnFailure
}

/** Where a [TurnMachine] stands. */
internal sealed interface TurnState {
    /** [TurnMachine.allocate] was not called yet. */
    public data object Idle : TurnState

    /** The Allocate exchange is in flight. */
    public data object Allocating : TurnState

    /** [relayed] is ours until the lifetime runs out unrefreshed. */
    public class Allocated(
        public val relayed: TransportAddress,
    ) : TurnState

    /** Deallocated on purpose (Refresh with LIFETIME 0). */
    public data object Released : TurnState

    public class Failed(
        public val why: TurnFailure,
    ) : TurnState
}

/** Whether the machine moves a peer onto a channel (RFC 8656 section 12) once its permission exists. */
internal sealed interface TurnChannels {
    /** Always Send and Data indications. */
    public data object Off : TurnChannels

    /** Bind a channel per peer once its permission is installed; ChannelData (4 bytes of header) from then on. */
    public data object Bind : TurnChannels
}

/**
 * A TURN client (RFC 8656) as a layer over a [DatagramMachine]: allocate, refresh, permissions and channels over UDP, with the
 * long-term credential, and **the relayed address as one more local end of the machine above** ([upper]).
 *
 * Below this layer: the end [local], which talks to the TURN [server]. Above it: the ends the host carries (passed through
 * untouched) and the relayed end, named by the key [relayedKey] once [state] is [TurnState.Allocated]. A datagram [upper] puts
 * from the relayed end to a peer leaves as a Send indication or ChannelData towards the server; Data indications and ChannelData
 * from the server reach [upper] as datagrams from the peer on the relayed end. The relay is a route like any other: the machine
 * keeps its own [PathEpoch] for it, which moves each time a new allocation appears.
 *
 * A put to a peer without a permission is **not now** ([Put.Full]): the machine asks for the permission, and the layer above
 * keeps its datagram and writes it again at the next flush. Everything on the server's clock is kept on the machine's: Refresh
 * and permission and channel re-installation follow [maintenance], and an unanswered round comes back sooner.
 *
 * Signals are hints: a refusal the network reports for the server only brings nothing forward and ends nothing; only the
 * server's own answer (a refused Refresh) or a lost local end removes the allocation.
 */
internal class TurnMachine internal constructor(
    upper: DatagramMachine,
    private val local: PeerKey,
    private val server: PeerKey,
    private val username: String,
    private val password: String,
    private val factory: BufferFactory,
    private val random: Random,
    private val maintenance: TurnMaintenance = TurnMaintenance.Renewing(),
    private val channels: TurnChannels = TurnChannels.Bind,
    private val policy: StunRetransmitPolicy = StunRetransmitPolicy(),
) : PassingLayer(upper) {
    public constructor(
        upper: DatagramMachine,
        local: PeerKey,
        server: PeerKey,
        username: String,
        password: String,
        factory: BufferFactory,
        maintenance: TurnMaintenance = TurnMaintenance.Renewing(),
        channels: TurnChannels = TurnChannels.Bind,
        policy: StunRetransmitPolicy = StunRetransmitPolicy(),
    ) : this(upper, local, server, username, password, factory, EntropyRandom(), maintenance, channels, policy)

    /** Where the allocation stands. */
    public var state: TurnState = TurnState.Idle
        private set

    /** The key of the relayed end once allocated; [PeerKey.Unknown] before. */
    public var relayedKey: PeerKey = PeerKey.Unknown
        private set

    /** CreatePermission and ChannelBind requests the server answered with an error, oldest first. */
    public val refusals: List<TurnPermissionRefusal> get() = refused

    private sealed interface Want {
        data object Nothing : Want

        data object Allocate : Want

        data object Release : Want
    }

    private sealed interface Credential {
        data object Unchallenged : Credential

        class Challenged(
            val realm: String,
            val nonce: String,
            val key: ReadBuffer,
        ) : Credential
    }

    private sealed interface Kind {
        data object Allocate : Kind

        class Refresh(
            val seconds: Int,
        ) : Kind

        /** One permission per IP address, the port ignored (RFC 8656 section 9): [hosts] are keys with port 0. */
        class Permit(
            val hosts: List<PeerKey>,
        ) : Kind

        class Bind(
            val peer: PeerKey,
            val number: Int,
        ) : Kind
    }

    private class Request(
        val kind: Kind,
        val attempt: Int,
        val tx: StunTransaction,
    ) {
        var started = false
        var refusal: Refusal = Refusal.None
    }

    /**
     * A refusal the server did not sign, as some servers do not, may be anybody's (RFC 8489 section 9.2.5). It counts when the server's own
     * answer has not come by [Heard.until].
     */
    private sealed interface Refusal {
        data object None : Refusal

        class Heard(
            val error: StunErrorCode,
            val until: Nanos,
        ) : Refusal
    }

    private sealed interface Permission {
        data object None : Permission

        /** Asked at [retryAfter] machine time unless answered. */
        class Asked(
            val retryAfter: Long,
        ) : Permission

        data object Installed : Permission

        class Refused(
            val retryAfter: Long,
        ) : Permission
    }

    private sealed interface Channel {
        data object None : Channel

        class Binding(
            val number: Int,
        ) : Channel

        class Bound(
            val number: Int,
        ) : Channel

        /** The server refused the bind; asked again at [retryAfter] machine time, Send indications carry the datagrams until then. */
        class Refused(
            val retryAfter: Long,
        ) : Channel
    }

    private sealed interface Due {
        data object Never : Due

        class At(
            val raw: Long,
        ) : Due
    }

    private sealed interface Lent {
        data object None : Lent

        data object Below : Lent

        data object Scratch : Lent
    }

    private var want: Want = Want.Nothing
    private var credential: Credential = Credential.Unchallenged
    private var granted: Duration = DEFAULT_LIFETIME
    private var refreshDue: Due = Due.Never
    private var permissionDue: Due = Due.Never
    private var nextChannel = FIRST_CHANNEL
    private var now: Nanos = Nanos(0)
    private var lent: Lent = Lent.None

    private val requests = LinkedHashMap<TransactionId, Request>()

    /** RFC 8656 section 9: a permission is for an IP address, whatever the port. Keyed by the address with port 0. */
    private val permissions = HashMap<PeerKey, Permission>()

    /** RFC 8656 section 12: a channel is for a peer's transport address, address and port. */
    private val bound = HashMap<PeerKey, Channel>()
    private val channelOwner = HashMap<Int, PeerKey>()
    private val sends = ArrayList<ReadBuffer>()
    private val refused = ArrayList<TurnPermissionRefusal>()
    private val scratch: PlatformBuffer = factory.allocate(SCRATCH_BYTES.bytes)
    private val outlet = RelayOutlet()
    private var epoch: PathEpoch = PathEpoch.First
    private var seenBelow: PathEpoch = PathEpoch.First

    /** Starts the Allocate exchange at the next flush. */
    public fun allocate() {
        if (state == TurnState.Idle || state is TurnState.Failed || state == TurnState.Released) want = Want.Allocate
    }

    /**
     * Gives the allocation back (Refresh with LIFETIME 0) at the next flush. One the server was asked for and has not answered about is
     * given back as soon as it does; one that was never asked for is not.
     */
    public fun release() {
        want = if (state is TurnState.Allocated || state == TurnState.Allocating) Want.Release else Want.Nothing
    }

    /** Gives back the memory of every request in flight and of the scratch block. Call once, after the host stopped calling. */
    public fun free() {
        for (r in requests.values) r.tx.abandon()
        requests.clear()
        for (s in sends) s.freeIfNeeded()
        sends.clear()
        scratch.freeNativeMemory()
    }

    // ------------------------------------------------------------------------------------------------ requests

    private fun builder(
        method: StunMethod,
        id: TransactionId,
    ): StunMessageBuilder {
        val b = StunMessageBuilder.of(StunClass.Request, method, id, factory)
        b.addText(StunAttributeType.Username, username)
        val c = credential
        if (c is Credential.Challenged) {
            b.addText(StunAttributeType.Realm, c.realm)
            b.addText(StunAttributeType.Nonce, c.nonce)
        }
        return b
    }

    private fun issue(
        kind: Kind,
        attempt: Int,
    ) {
        val id = transactionId(random)
        val b =
            when (kind) {
                Kind.Allocate -> {
                    val a = builder(StunMethod.Allocate, id).add(RawAttribute.ofRequestedTransport(factory = factory))
                    if (server.toTransportAddress().ip is IpAddress.V6) {
                        a.add(RawAttribute.ofRequestedAddressFamily(TURN_FAMILY_IPV6, factory))
                    }
                    a
                }
                is Kind.Refresh -> builder(StunMethod.Refresh, id).add(RawAttribute.ofLifetime(kind.seconds.toUInt(), factory))
                is Kind.Permit -> {
                    val p = builder(StunMethod.CreatePermission, id)
                    for (host in kind.hosts) {
                        p.addXorAddress(StunAttributeType.XorPeerAddress, host.toTransportAddress(), id)
                    }
                    p
                }
                is Kind.Bind ->
                    builder(StunMethod.ChannelBind, id)
                        .add(RawAttribute.ofChannelNumber(kind.number.toUShort(), factory))
                        .addXorAddress(StunAttributeType.XorPeerAddress, kind.peer.toTransportAddress(), id)
            }
        (credential as? Credential.Challenged)?.let { b.addMessageIntegrity(it.key) }
        val repetitions =
            when (kind) {
                // Without them there is no path yet, so they are repeated as a check is.
                Kind.Allocate, is Kind.Permit -> policy.withGapsUpTo(maxOf(IceConfig.LONGEST_GAP, policy.rto))
                is Kind.Refresh, is Kind.Bind -> policy
            }
        requests[id] = Request(kind, attempt, StunTransaction(id, b.encode(), repetitions))
    }

    private fun challengeFrom(m: StunMessage): Credential.Challenged? {
        val realm = m.firstOrNull(StunAttributeType.Realm)?.asText() ?: (credential as? Credential.Challenged)?.realm ?: return null
        val nonce = m.firstOrNull(StunAttributeType.Nonce)?.asText() ?: return null
        return Credential.Challenged(realm, nonce, longTermCredentialKey(username, realm, password))
    }

    /** Whether [m] answers [r]. A challenge is never signed; for everything else [r] waits on when it is not. */
    private fun counts(
        m: StunMessage,
        r: Request,
        at: Nanos,
    ): Boolean {
        if (m.isDamaged()) return false
        val c = credential
        if (c !is Credential.Challenged || m.verifyMessageIntegrity(c.key, factory)) return true
        if (m.messageType.stunClass != StunClass.ErrorResponse) return false
        val error = m.firstOrNull(StunAttributeType.ErrorCode)?.asErrorCode() ?: StunErrorCode(0, "")
        if (error.code == UNAUTHORIZED || error.code == STALE_NONCE) return true
        if (r.refusal == Refusal.None) r.refusal = Refusal.Heard(error, Nanos(at.raw + REFUSAL_WAIT.inWholeNanoseconds))
        return false
    }

    private fun answered(
        r: Request,
        m: StunMessage,
        at: Nanos,
    ) {
        if (m.messageType.stunClass == StunClass.ErrorResponse) {
            val error = m.firstOrNull(StunAttributeType.ErrorCode)?.asErrorCode() ?: StunErrorCode(0, "")
            val stale = error.code == UNAUTHORIZED || error.code == STALE_NONCE
            // A challenge says that nothing was allocated: there is nothing left to give back, so it is not asked for again.
            val unwanted = r.kind == Kind.Allocate && want == Want.Release
            val challenge = if (stale && !unwanted && r.attempt < MAX_CHALLENGES) challengeFrom(m) else null
            if (challenge != null) {
                credential = challenge
                issue(r.kind, r.attempt + 1)
                return
            }
            failed(r.kind, error, at)
            return
        }
        succeeded(r.kind, m, at)
    }

    private fun succeeded(
        kind: Kind,
        m: StunMessage,
        at: Nanos,
    ) {
        when (kind) {
            Kind.Allocate -> {
                val relayed = m.firstOrNull(StunAttributeType.XorRelayedAddress)?.asXorMappedAddress(m.transactionId)
                if (relayed == null) {
                    state = TurnState.Failed(TurnFailure.MalformedResponse)
                    return
                }
                granted = m.firstOrNull(StunAttributeType.Lifetime)?.asLifetimeSeconds()?.let { it.toLong().seconds } ?: DEFAULT_LIFETIME
                relayedKey = relayed.toPeerKey()
                epoch = epoch.next()
                state = TurnState.Allocated(relayed)
                scheduleRefresh(at)
                schedulePermissions(at)
                upper.onReady(PeerKey.Unknown, relayedKey, LinkInfo.Nothing, at)
            }
            is Kind.Refresh -> {
                if (kind.seconds == 0) {
                    state = TurnState.Released
                    refreshDue = Due.Never
                    permissionDue = Due.Never
                } else {
                    granted = m.firstOrNull(StunAttributeType.Lifetime)?.asLifetimeSeconds()?.let { it.toLong().seconds } ?: granted
                    scheduleRefresh(at)
                }
            }
            is Kind.Permit -> for (h in kind.hosts) permissions[h] = Permission.Installed
            is Kind.Bind -> {
                permissions[hostOf(kind.peer)] = Permission.Installed // a ChannelBind installs the permission as well
                bound[kind.peer] = Channel.Bound(kind.number)
                channelOwner[kind.number] = kind.peer
            }
        }
    }

    private fun failed(
        kind: Kind,
        error: StunErrorCode,
        at: Nanos,
    ) {
        val retryAt = at.raw + ((maintenance as? TurnMaintenance.Renewing)?.permissionRetryDelay ?: RETRY_FALLBACK).inWholeNanoseconds
        when (kind) {
            Kind.Allocate -> state = TurnState.Failed(TurnFailure.Rejected(error))
            is Kind.Refresh -> {
                refreshDue = Due.Never
                permissionDue = Due.Never
                state = TurnState.Failed(TurnFailure.Gone(error))
                // Reported, not repaired: the layer above (ICE) decides whether to gather again or restart, and asks for a new
                // allocation with [allocate] if it wants one. Nothing here allocates another address.
                if (relayedKey != PeerKey.Unknown) upper.onLinkLost(relayedKey, DatagramRefusal.LinkRefusal.Closed, at)
            }
            is Kind.Permit ->
                for (h in kind.hosts) {
                    permissions[h] = Permission.Refused(retryAt)
                    refused += TurnPermissionRefusal(relayAddress(), h.toTransportAddress(), error)
                }
            is Kind.Bind -> {
                bound[kind.peer] = Channel.Refused(retryAt)
                refused += TurnPermissionRefusal(relayAddress(), kind.peer.toTransportAddress(), error)
            }
        }
    }

    private fun relayAddress(): TransportAddress = (state as? TurnState.Allocated)?.relayed ?: server.toTransportAddress()

    private fun timedOut(
        r: Request,
        at: Nanos,
    ) {
        when (val kind = r.kind) {
            Kind.Allocate -> state = TurnState.Failed(TurnFailure.NoResponse)
            is Kind.Refresh ->
                if (kind.seconds != 0) refreshDue = Due.At(at.raw + retryDelay().inWholeNanoseconds) else state = TurnState.Released
            is Kind.Permit -> for (h in kind.hosts) permissions[h] = Permission.None
            is Kind.Bind -> bound[kind.peer] = Channel.None
        }
    }

    private fun retryDelay(): Duration = (maintenance as? TurnMaintenance.Renewing)?.refreshRetryDelayFor(granted) ?: granted

    private fun scheduleRefresh(at: Nanos) {
        refreshDue =
            when (val m = maintenance) {
                is TurnMaintenance.Renewing -> Due.At(at.raw + m.refreshDelayFor(granted).inWholeNanoseconds)
                TurnMaintenance.None -> Due.Never
            }
    }

    private fun schedulePermissions(at: Nanos) {
        permissionDue =
            when (val m = maintenance) {
                is TurnMaintenance.Renewing -> Due.At(at.raw + m.permissionRefreshDelay.inWholeNanoseconds)
                TurnMaintenance.None -> Due.Never
            }
    }

    private fun maintain(at: Nanos) {
        val r = refreshDue
        if (r is Due.At && r.raw <= at.raw) {
            refreshDue = Due.Never
            issue(Kind.Refresh(granted.inWholeSeconds.toInt()), 0)
        }
        val p = permissionDue
        if (p is Due.At && p.raw <= at.raw) {
            schedulePermissions(at)
            val installed = permissions.filter { it.value == Permission.Installed }.keys.toList()
            if (installed.isNotEmpty()) issue(Kind.Permit(installed), 0)
            for ((peer, c) in bound.entries.toList()) {
                if (c is Channel.Bound) issue(Kind.Bind(peer, c.number), 0)
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ inbound

    /** What the layer above is given of a datagram that came through the relay: from its sender, to the relayed end. */
    private val up = Arrived()

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val on = d.on
        val payload = d.payload
        this.now = now
        if (from != server || on != local || payload.remaining() == 0) {
            upper.onDatagram(d, now)
            return
        }
        val first = payload.get(payload.position()).toInt() and 0xFF
        if (first in CHANNEL_DATA_FIRST_BYTES) onChannelData(d, now) else onStun(d, now)
    }

    private fun onChannelData(
        d: Arrived,
        now: Nanos,
    ) {
        val payload = d.payload
        if (payload.remaining() < CHANNEL_HEADER_BYTES) return
        val at = payload.position()
        val end = payload.limit()
        val number = ((payload.get(at).toInt() and 0xFF) shl BYTE_BITS) or (payload.get(at + 1).toInt() and 0xFF)
        val length = ((payload.get(at + 2).toInt() and 0xFF) shl BYTE_BITS) or (payload.get(at + 3).toInt() and 0xFF)
        val peer = channelOwner[number] ?: return
        if (CHANNEL_HEADER_BYTES + length > end - at || relayedKey == PeerKey.Unknown) return
        payload.setLimit(at + CHANNEL_HEADER_BYTES + length)
        payload.position(at + CHANNEL_HEADER_BYTES)
        try {
            up.relay(d, peer, relayedKey, payload)
            upper.onDatagram(up, now)
        } finally {
            payload.setLimit(end)
            payload.position(at)
        }
    }

    private fun onStun(
        d: Arrived,
        now: Nanos,
    ) {
        val payload = d.payload
        val message = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
        try {
            when (message.messageType.stunClass) {
                StunClass.Indication -> {
                    if (message.messageType.method != StunMethod.Data || relayedKey == PeerKey.Unknown) return
                    val peer =
                        message.firstOrNull(StunAttributeType.XorPeerAddress)?.asXorMappedAddress(message.transactionId)?.toPeerKey()
                            ?: return
                    val data = message.firstOrNull(StunAttributeType.Data) ?: return
                    up.relay(d, peer, relayedKey, data.value)
                    upper.onDatagram(up, now)
                }
                StunClass.SuccessResponse, StunClass.ErrorResponse -> {
                    val r = requests[message.transactionId] ?: return
                    if (!counts(message, r, now)) return
                    val out = r.tx.handle(StunTransactionEvent.ResponseReceived(message), now.toInstant())
                    for (o in out) if (o is StunTransactionOutput.Completed) answered(r, o.response, now)
                    requests.remove(message.transactionId)
                }
                StunClass.Request -> Unit
            }
        } finally {
            message.release()
        }
    }

    /** The end the server is asked over is this layer's own. The relayed one is ready when the server has given it. */
    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) {
        if (on != local) upper.onReady(peer, on, info, now)
    }

    /** Of a datagram the server relayed, the part that says whose it was is gone with the rest. */
    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) {
        when {
            on != local -> upper.onCut(from, on, now)
            relayedKey != PeerKey.Unknown -> upper.onCut(PeerKey.Unknown, relayedKey, now)
        }
    }

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) {
        // The server refusing us is a hint with nothing to act on (the retransmissions decide); a peer's refusal belongs above.
        if (on == local && peer == server) return
        upper.onPeerRefused(peer, if (on == local) relayedKey else on, why, now)
    }

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) {
        if (on == local) {
            for (r in requests.values) r.tx.abandon()
            requests.clear()
            for (s in sends) s.freeIfNeeded()
            sends.clear()
            val isTold = state is TurnState.Failed // that the relayed end is gone, if there was one
            if (state is TurnState.Allocated || state == TurnState.Allocating) state = TurnState.Failed(TurnFailure.LinkLost)
            refreshDue = Due.Never
            permissionDue = Due.Never
            if (relayedKey != PeerKey.Unknown && !isTold) upper.onLinkLost(relayedKey, why, now)
        } else {
            upper.onLinkLost(on, why, now)
        }
    }

    // ------------------------------------------------------------------------------------------------ flush

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        this.now = now
        outlet.bind(out)
        val instant = now.toInstant()
        when (want) {
            Want.Allocate ->
                if (state == TurnState.Idle || state is TurnState.Failed || state == TurnState.Released) {
                    // A new allocation owns nothing of the old one: no permission, no channel, no address.
                    permissions.clear()
                    bound.clear()
                    channelOwner.clear()
                    for (r in requests.values) r.tx.abandon()
                    requests.clear()
                    relayedKey = PeerKey.Unknown
                    state = TurnState.Allocating
                    issue(Kind.Allocate, 0)
                }
            Want.Release -> if (state is TurnState.Allocated) issue(Kind.Refresh(0), 0)
            Want.Nothing -> Unit
        }
        if (want != Want.Release || state != TurnState.Allocating) want = Want.Nothing
        if (state is TurnState.Allocated) maintain(now)
        val finished = ArrayList<TransactionId>()
        for ((id, r) in requests.entries.toList()) {
            if (!r.started) {
                r.started = true
                collect(r.tx.handle(StunTransactionEvent.Start, instant))
            }
            val refusal = r.refusal
            if (refusal is Refusal.Heard && refusal.until.raw <= now.raw) {
                r.tx.abandon()
                requests.remove(id)
                failed(r.kind, refusal.error, now)
                continue
            }
            val due = r.tx.nextDeadline()
            if (due != null && due.toNanos().raw <= now.raw) {
                for (o in r.tx.handle(StunTransactionEvent.TimerExpired, instant)) {
                    when (o) {
                        is StunTransactionOutput.SendRequest -> sends += o.datagram
                        is StunTransactionOutput.Failed -> {
                            timedOut(r, now)
                            finished += id
                        }
                        is StunTransactionOutput.Completed -> Unit
                    }
                }
            }
        }
        for (id in finished) requests.remove(id)
        var wake = upper.onFlush(outlet, now)
        // Requests the layer above caused (a permission, a channel) are sent in this same flush.
        for (r in requests.values.toList()) {
            if (!r.started) {
                r.started = true
                collect(r.tx.handle(StunTransactionEvent.Start, instant))
            }
        }
        val it = sends.iterator()
        while (it.hasNext()) {
            val bytes = it.next()
            if (out.put(server, local, bytes) == Put.Full) break
            it.remove()
            bytes.freeIfNeeded() // put copied it into the host's block
        }
        if (sends.isNotEmpty()) wake = wake.earlier(DatagramWake.at(now))
        for (r in requests.values) {
            r.tx.nextDeadline()?.let { wake = wake.earlier(DatagramWake.at(it.toNanos())) }
            (r.refusal as? Refusal.Heard)?.let { wake = wake.earlier(DatagramWake.at(it.until)) }
        }
        (refreshDue as? Due.At)?.let { wake = wake.earlier(DatagramWake.at(Nanos(it.raw))) }
        (permissionDue as? Due.At)?.let { wake = wake.earlier(DatagramWake.at(Nanos(it.raw))) }
        return wake
    }

    private fun collect(outs: List<StunTransactionOutput>) {
        for (o in outs) if (o is StunTransactionOutput.SendRequest) sends += o.datagram
    }

    // ------------------------------------------------------------------------------------------------ outbound

    /** The IP address of [peer] as a key: the same key for every port. */
    private fun hostOf(peer: PeerKey): PeerKey =
        when (peer.family) {
            PeerFamily.V4 -> PeerKey.v4(0, peer.ipv4)
            PeerFamily.V6 -> PeerKey.v6(0, peer.ipv6Hi.toLong(), peer.ipv6Lo.toLong())
            PeerFamily.Unknown -> peer
        }

    /** Whether a datagram to [to] may go now; asks for the permission (and the channel) when it may not. */
    private fun ready(to: PeerKey): Boolean {
        val host = hostOf(to)
        when (val p = permissions[host] ?: Permission.None) {
            Permission.Installed -> Unit
            is Permission.Asked -> {
                if (now.raw >= p.retryAfter) askPermission(host)
                return false
            }
            is Permission.Refused -> {
                if (now.raw >= p.retryAfter) askPermission(host)
                return false
            }
            Permission.None -> {
                askPermission(host)
                return false
            }
        }
        if (channels == TurnChannels.Bind && nextChannel <= LAST_CHANNEL) {
            val c = bound[to] ?: Channel.None
            if (c == Channel.None || (c is Channel.Refused && now.raw >= c.retryAfter)) {
                val number = nextChannel++
                bound[to] = Channel.Binding(number)
                issue(Kind.Bind(to, number), 0)
            }
        }
        return true
    }

    /** Asks for the permission for [peer]'s host unless it was asked for before; whether a request waits for the next flush. */
    internal fun permit(peer: PeerKey): Boolean {
        val host = hostOf(peer)
        if (state !is TurnState.Allocated || host in permissions) return false
        askPermission(host)
        return true
    }

    private fun askPermission(host: PeerKey) {
        permissions[host] = Permission.Asked(now.raw + policy.rto.inWholeNanoseconds * RETRY_ASK_RTOS)
        issue(Kind.Permit(listOf(host)), 0)
    }

    /** Header bytes in front of the data for a datagram to [to]. */
    private fun overhead(to: PeerKey): Int {
        val c = bound[to]
        if (c is Channel.Bound) return CHANNEL_HEADER_BYTES
        val v6 = to.toTransportAddress().ip is IpAddress.V6
        return STUN_HEADER_BYTES + TLV_HEADER_BYTES + (if (v6) ADDRESS_V6_BYTES else ADDRESS_V4_BYTES) + TLV_HEADER_BYTES
    }

    /** Writes [data] for [to] as ChannelData or a Send indication into [into]; false when it does not fit. */
    private fun frame(
        into: WriteBuffer,
        to: PeerKey,
        data: ReadBuffer,
    ): Boolean {
        val length = data.remaining()
        val c = bound[to]
        if (c is Channel.Bound) {
            if (into.remaining() < CHANNEL_HEADER_BYTES + length) return false
            into.writeUShort(c.number.toUShort())
            into.writeUShort(length.toUShort())
            into.write(data)
            return true
        }
        val padded = length + ((ALIGNMENT - length % ALIGNMENT) % ALIGNMENT)
        val v6 = to.toTransportAddress().ip is IpAddress.V6
        val addressBytes = if (v6) ADDRESS_V6_BYTES else ADDRESS_V4_BYTES
        val total = STUN_HEADER_BYTES + TLV_HEADER_BYTES + addressBytes + TLV_HEADER_BYTES + padded
        if (into.remaining() < total) return false
        val id = transactionId(random)
        into.writeUShort(SEND_INDICATION_TYPE)
        into.writeUShort((total - STUN_HEADER_BYTES).toUShort())
        into.writeUInt(Stun.MAGIC_COOKIE)
        into.writeUInt(id.w0)
        into.writeUInt(id.w1)
        into.writeUInt(id.w2)
        into.writeUShort(StunAttributeType.XorPeerAddress.value)
        into.writeUShort(addressBytes.toUShort())
        into.writeByte(0)
        val address = to.toTransportAddress()
        when (val ip = address.ip) {
            is IpAddress.V4 -> {
                into.writeByte(FAMILY_V4)
                into.writeUShort((address.port.toInt() xor PORT_XOR).toUShort())
                into.writeUInt(ip.bits xor Stun.MAGIC_COOKIE)
            }
            is IpAddress.V6 -> {
                into.writeByte(FAMILY_V6)
                into.writeUShort((address.port.toInt() xor PORT_XOR).toUShort())
                into.writeULong(ip.hi xor ((Stun.MAGIC_COOKIE.toULong() shl WORD_BITS) or id.w0.toULong()))
                into.writeULong(ip.lo xor ((id.w1.toULong() shl WORD_BITS) or id.w2.toULong()))
            }
        }
        into.writeUShort(StunAttributeType.Data.value)
        into.writeUShort(length.toUShort())
        into.write(data)
        repeat(padded - length) { into.writeByte(0) }
        return true
    }

    /** What the layer above writes through: the relayed end goes to the server, every other end passes through. */
    private inner class RelayOutlet : DatagramOutlet {
        private lateinit var below: DatagramOutlet

        fun bind(out: DatagramOutlet) {
            below = out
        }

        private fun relayed(from: PeerKey): Boolean = relayedKey != PeerKey.Unknown && from == relayedKey && state is TurnState.Allocated

        override fun buffer(on: PeerKey): WriteBuffer {
            if (!relayed(on)) {
                lent = Lent.Below
                return below.buffer(on)
            }
            lent = Lent.Scratch
            scratch.resetForWrite()
            val room =
                below.maxPayload(server, local).fold(
                    known = { maxOf(0, it.toIntOrThrow() - MAX_OVERHEAD_BYTES) },
                    unknown = { scratch.capacity },
                )
            scratch.setLimit(minOf(room, scratch.capacity))
            return scratch
        }

        override fun cut(
            to: PeerKey,
            with: SendOptions,
        ): Put {
            val was = lent
            lent = Lent.None
            if (was != Lent.Scratch) return if (was == Lent.Below) below.cut(to, with) else Put.Full
            val written = scratch.position()
            if (written == 0) return Put.Full
            scratch.setLimit(written)
            scratch.position(0)
            val sent = sendRelayed(to, scratch, with)
            scratch.resetForWrite()
            return sent
        }

        override fun put(
            to: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            with: SendOptions,
        ): Put = if (relayed(on)) sendRelayed(to, payload, with) else below.put(to, on, payload, with)

        private fun sendRelayed(
            to: PeerKey,
            data: ReadBuffer,
            with: SendOptions,
        ): Put {
            if (data.remaining() == 0 || !ready(to)) return Put.Full
            val room = below.buffer(local)
            if (!frame(room, to, data)) return Put.Full
            return below.cut(server, with)
        }

        override fun maxPayload(
            to: PeerKey,
            on: PeerKey,
        ): PayloadLimit =
            if (!relayed(on)) {
                below.maxPayload(to, on)
            } else {
                below.maxPayload(server, local).fold(
                    known = { PayloadLimit.of(maxOf(1, it.toIntOrThrow() - overhead(to))) },
                    unknown = { PayloadLimit.Unknown },
                )
            }

        override fun carries(end: PeerKey): EndCarried = below.carries(if (relayed(end)) local else end)

        override fun pathEpoch(on: PeerKey): PathEpoch {
            if (!relayed(on)) return below.pathEpoch(on)
            // The relay's own epoch moves with each new allocation, and with the route of the link the server is reached over.
            val under = below.pathEpoch(local)
            if (under != seenBelow) {
                seenBelow = under
                epoch = epoch.next()
            }
            return epoch
        }
    }

    private companion object {
        const val UNAUTHORIZED = 401
        const val STALE_NONCE = 438

        /** The first challenge is expected; one more covers a nonce that went stale in between. */
        const val MAX_CHALLENGES = 2

        /** In this time the request has been sent twice more, at the default pace. */
        val REFUSAL_WAIT = 1500.milliseconds
        val DEFAULT_LIFETIME: Duration = 600.seconds
        val RETRY_FALLBACK: Duration = 15.seconds
        const val RETRY_ASK_RTOS = 16L
        const val SCRATCH_BYTES = 2048

        /** RFC 8656 section 12: channel numbers 0x4000 to 0x4FFF (0x5000 to 0x7FFF are reserved). */
        const val FIRST_CHANNEL = 0x4000
        const val LAST_CHANNEL = 0x4FFF
        val CHANNEL_DATA_FIRST_BYTES = 0x40..0x7F
        const val CHANNEL_HEADER_BYTES = 4
        const val STUN_HEADER_BYTES = 20
        const val TLV_HEADER_BYTES = 4
        const val ADDRESS_V4_BYTES = 8
        const val ADDRESS_V6_BYTES = 20
        const val MAX_OVERHEAD_BYTES = STUN_HEADER_BYTES + TLV_HEADER_BYTES + ADDRESS_V6_BYTES + TLV_HEADER_BYTES + 3
        const val ALIGNMENT = 4
        val SEND_INDICATION_TYPE: UShort = 0x0016u
        const val FAMILY_V4: Byte = 1
        const val FAMILY_V6: Byte = 2
        const val PORT_XOR = 0x2112
        const val WORD_BITS = 32
        const val BYTE_BITS = 8
    }
}

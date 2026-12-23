@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.datagramsim

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.writeUShort
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunErrorCode
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.asChannelNumber
import com.ditchoom.webrtc.stun.asLifetimeSeconds
import com.ditchoom.webrtc.stun.asText
import com.ditchoom.webrtc.stun.asXorMappedAddress
import com.ditchoom.webrtc.stun.longTermCredentialKey
import com.ditchoom.webrtc.stun.ofLifetime
import com.ditchoom.webrtc.stun.toPeerKey
import com.ditchoom.webrtc.stun.toTransportAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A TURN server (RFC 8656) as a machine for the tests: long-term credentials with a nonce the test can rotate, one relayed end per
 * allocation taken from [relayEnds] (each is a link the test hosts on the same net), permissions of 300 s, channels of 600 s and
 * allocations that die when their lifetime runs out unrefreshed, all on the machine clock. It counts what it saw so a test can
 * say what went over the wire.
 */
internal class TurnServerMachine(
    private val serverEnd: PeerKey,
    relayEnds: List<PeerKey>,
    private val factory: BufferFactory,
    private val users: Map<String, String>,
    private var realm: String = "turn.test",
    private val lifetime: Duration = 600.seconds,
    private val permissionLifetime: Duration = 300.seconds,
    private val quota: AllocationQuota = AllocationQuota.Unlimited,
) : DatagramMachine {
    /** How many allocations one user may hold at once. */
    sealed interface AllocationQuota {
        data object Unlimited : AllocationQuota

        /** A user at [allocations] live allocations is refused the next with 486 (RFC 8656 section 7.2). */
        class PerUser(
            val allocations: Int,
        ) : AllocationQuota
    }

    private class Alloc(
        val txid: com.ditchoom.webrtc.stun.TransactionId,
        val user: String,
        val client: PeerKey,
        val relayEnd: PeerKey,
        var expires: Long,
    ) {
        val permissions = HashMap<String, Long>()
        val channels = HashMap<Int, PeerKey>()
        val numbers = HashMap<PeerKey, Int>()
    }

    private class Out(
        val to: PeerKey,
        val from: PeerKey,
        val bytes: ReadBuffer,
    )

    private val free = ArrayDeque(relayEnds)
    private val allocs = HashMap<PeerKey, Alloc>() // by client
    private val byRelay = HashMap<PeerKey, Alloc>()
    private val outs = ArrayList<Out>()
    private var nonce = "nonce-0"
    private var nonces = 0
    private var now = 0L

    var allocationsMade = 0
        private set
    var refreshes = 0
        private set
    var deallocations = 0
        private set
    var permissionsInstalled = 0
        private set
    var channelsBound = 0
        private set
    var indicationsIn = 0
        private set
    var channelDataIn = 0
        private set
    var relayedToPeers = 0
        private set
    var dataIndicationsOut = 0
        private set
    var channelDataOut = 0
        private set
    var requestsSeen = 0
        private set

    /** Allocate requests refused with 486 because the user held its quota. */
    var quotaRefusals = 0
        private set

    /** How many times [rotateRealm] ran. */
    var realmRotations = 0
        private set

    /** Requests refused 401 because they were signed with a realm the server had left. */
    var staleRealmChallenges = 0
        private set
    var permissionRequests = 0
        private set

    val live: Int get() = allocs.size

    /** The server lost every allocation (a restart, an operator): the next Refresh is answered 437, as RFC 8656 section 8 says. */
    fun forgetAllocations() {
        for (a in allocs.values.toList()) drop(a)
    }

    /** The next request is answered 438 Stale Nonce with a fresh one (RFC 8656 section 10). */
    fun rotateNonce() {
        nonce = "nonce-${++nonces}"
    }

    /**
     * The server's realm becomes [next], as when an operator restarts it with another name: a key derived from the old realm no longer
     * verifies, so the next request signed with it is answered 401 with the new realm (not 438, the credentials are invalid now).
     */
    fun rotateRealm(next: String) {
        realm = next
        realmRotations++
    }

    private fun error(
        m: StunMessage,
        code: Int,
        reason: String,
    ): ReadBuffer {
        val b = StunMessageBuilder.of(StunClass.ErrorResponse, m.messageType.method, m.transactionId, factory)
        b.add(RawAttribute.ofErrorCode(StunErrorCode(code, reason), factory))
        b.add(RawAttribute.ofText(StunAttributeType.Realm, realm, factory))
        b.add(RawAttribute.ofText(StunAttributeType.Nonce, nonce, factory))
        return b.encode()
    }

    /** Whether a refusal is signed as RFC 8489 section 9.2.4 wants it. Not every server does. */
    var signsRefusals = true

    private fun refusal(
        m: StunMessage,
        code: Int,
        reason: String,
        key: ReadBuffer,
    ): ReadBuffer {
        val b = StunMessageBuilder.of(StunClass.ErrorResponse, m.messageType.method, m.transactionId, factory)
        b.add(RawAttribute.ofErrorCode(StunErrorCode(code, reason), factory))
        if (signsRefusals) b.addMessageIntegrity(key)
        return b.encode()
    }

    private fun bufferOf(bytes: ByteArray): ReadBuffer {
        val b = factory.allocate(maxOf(1, bytes.size).bytes)
        b.writeBytes(bytes, 0, bytes.size)
        b.resetForRead()
        return b
    }

    private fun ip(peer: PeerKey): String = peer.toTransportAddress().ip.toString()

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val on = d.on
        val payload = d.payload
        this.now = now.raw
        if (payload.remaining() == 0) return
        val first = payload.get(payload.position()).toInt() and 0xFF
        val alloc = byRelay[on]
        if (alloc != null) {
            fromPeer(alloc, from, payload)
        } else if (on == serverEnd) {
            if (first in 0x40..0x7F) fromClientChannel(from, payload) else fromClientStun(from, payload)
        }
    }

    private fun fromPeer(
        a: Alloc,
        peer: PeerKey,
        payload: ReadBuffer,
    ) {
        val expiry = a.permissions[ip(peer)] ?: return
        if (expiry <= now) return
        val data = payload.readByteArray(payload.remaining()).copyOf() // on js the array is the lent memory itself
        val number = a.numbers[peer]
        if (number != null) {
            val buf = factory.allocate((CHANNEL_HEADER + data.size).bytes)
            buf.writeUShort(number.toUShort())
            buf.writeUShort(data.size.toUShort())
            buf.writeBytes(data, 0, data.size)
            buf.resetForRead()
            outs += Out(a.client, serverEnd, buf)
            channelDataOut++
        } else {
            val id = TransactionId.fresh()
            val b = StunMessageBuilder.of(StunClass.Indication, StunMethod.Data, id, factory)
            b.add(RawAttribute.ofXorAddress(StunAttributeType.XorPeerAddress, peer.toTransportAddress(), id, factory))
            b.add(RawAttribute.ofRaw(StunAttributeType.Data, bufferOf(data)))
            outs += Out(a.client, serverEnd, b.encode())
            dataIndicationsOut++
        }
    }

    private fun fromClientChannel(
        client: PeerKey,
        payload: ReadBuffer,
    ) {
        val a = allocs[client] ?: return
        if (payload.remaining() < CHANNEL_HEADER) return
        val at = payload.position()
        val number = ((payload.get(at).toInt() and 0xFF) shl 8) or (payload.get(at + 1).toInt() and 0xFF)
        val length = ((payload.get(at + 2).toInt() and 0xFF) shl 8) or (payload.get(at + 3).toInt() and 0xFF)
        val peer = a.channels[number] ?: return
        channelDataIn++
        payload.position(at + CHANNEL_HEADER)
        payload.setLimit(at + CHANNEL_HEADER + length)
        relay(a, peer, payload)
    }

    private fun relay(
        a: Alloc,
        peer: PeerKey,
        data: ReadBuffer,
    ) {
        val expiry = a.permissions[ip(peer)] ?: return
        if (expiry <= now) return
        val copy = factory.allocate(maxOf(1, data.remaining()).bytes)
        copy.write(data)
        copy.resetForRead()
        outs += Out(peer, a.relayEnd, copy)
        relayedToPeers++
    }

    private fun fromClientStun(
        client: PeerKey,
        payload: ReadBuffer,
    ) {
        val m = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
        try {
            when (m.messageType.stunClass) {
                StunClass.Indication -> {
                    if (m.messageType.method != StunMethod.Send) return
                    indicationsIn++
                    val a = allocs[client] ?: return
                    val peer = m.firstOrNull(StunAttributeType.XorPeerAddress)?.asXorMappedAddress(m.transactionId)?.toPeerKey() ?: return
                    val data = m.firstOrNull(StunAttributeType.Data)?.value ?: return
                    relay(a, peer, data)
                }
                StunClass.Request -> request(client, m)
                else -> Unit
            }
        } finally {
            m.release()
        }
    }

    private fun request(
        client: PeerKey,
        m: StunMessage,
    ) {
        val method = m.messageType.method
        if (method != StunMethod.Allocate &&
            method != StunMethod.Refresh &&
            method != StunMethod.CreatePermission &&
            method != StunMethod.ChannelBind
        ) {
            return
        }
        requestsSeen++
        val user = m.firstOrNull(StunAttributeType.Username)?.asText()
        val password = user?.let { users[it] }
        if (m.firstOrNull(StunAttributeType.MessageIntegrity) == null || password == null) {
            outs += Out(client, serverEnd, error(m, 401, "Unauthorized"))
            return
        }
        if (m.firstOrNull(StunAttributeType.Nonce)?.asText() != nonce) {
            outs += Out(client, serverEnd, error(m, 438, "Stale Nonce"))
            return
        }
        val key = longTermCredentialKey(user, realm, password)
        if (!m.verifyMessageIntegrity(key, factory)) {
            if (realmRotations > 0 && m.firstOrNull(StunAttributeType.Realm)?.asText() != realm) staleRealmChallenges++
            outs += Out(client, serverEnd, error(m, 401, "Unauthorized"))
            return
        }
        val ok = StunMessageBuilder.of(StunClass.SuccessResponse, method, m.transactionId, factory)
        val a = allocs[client]
        when (method) {
            StunMethod.Allocate -> {
                // A retransmission (the same transaction id) is answered with the same success again (RFC 8489 section 6.3.2); any other
                // Allocate on a live allocation is a mismatch.
                if (a != null && a.txid != m.transactionId) {
                    outs += Out(client, serverEnd, refusal(m, 437, "Allocation Mismatch", key))
                    return
                }
                val live =
                    a ?: run {
                        if (quota is AllocationQuota.PerUser && allocs.values.count { it.user == user } >= quota.allocations) {
                            quotaRefusals++
                            outs += Out(client, serverEnd, refusal(m, 486, "Allocation Quota Reached", key))
                            return
                        }
                        val end = free.removeFirstOrNull()
                        if (end == null) {
                            outs += Out(client, serverEnd, refusal(m, 508, "Insufficient Capacity", key))
                            return
                        }
                        val created = Alloc(m.transactionId, user, client, end, now + lifetime.inWholeNanoseconds)
                        allocs[client] = created
                        byRelay[end] = created
                        allocationsMade++
                        created
                    }
                ok.add(
                    RawAttribute.ofXorAddress(
                        StunAttributeType.XorRelayedAddress,
                        live.relayEnd.toTransportAddress(),
                        m.transactionId,
                        factory,
                    ),
                )
                ok.add(RawAttribute.ofLifetime(lifetime.inWholeSeconds.toUInt(), factory))
                ok.add(RawAttribute.ofXorMappedAddress(client.toTransportAddress(), m.transactionId, factory))
            }
            StunMethod.Refresh -> {
                if (a == null) {
                    outs += Out(client, serverEnd, refusal(m, 437, "Allocation Mismatch", key))
                    return
                }
                val asked = m.firstOrNull(StunAttributeType.Lifetime)?.asLifetimeSeconds()?.toLong() ?: lifetime.inWholeSeconds
                if (asked == 0L) {
                    drop(a)
                    deallocations++
                    ok.add(RawAttribute.ofLifetime(0u, factory))
                } else {
                    refreshes++
                    val granted = minOf(asked, lifetime.inWholeSeconds)
                    a.expires = now + granted.seconds.inWholeNanoseconds
                    ok.add(RawAttribute.ofLifetime(granted.toUInt(), factory))
                }
            }
            StunMethod.CreatePermission -> {
                permissionRequests++
                if (a == null) {
                    outs += Out(client, serverEnd, refusal(m, 437, "Allocation Mismatch", key))
                    return
                }
                for (p in m.attributes.filter { it.type == StunAttributeType.XorPeerAddress }) {
                    val peer = p.asXorMappedAddress(m.transactionId) ?: continue
                    a.permissions[peer.ip.toString()] = now + permissionLifetime.inWholeNanoseconds
                    permissionsInstalled++
                }
            }
            else -> {
                if (a == null) {
                    outs += Out(client, serverEnd, refusal(m, 437, "Allocation Mismatch", key))
                    return
                }
                val number = m.firstOrNull(StunAttributeType.ChannelNumber)?.asChannelNumber()?.toInt()
                val peer = m.firstOrNull(StunAttributeType.XorPeerAddress)?.asXorMappedAddress(m.transactionId)
                if (number == null || peer == null || number !in 0x4000..0x4FFF) {
                    outs += Out(client, serverEnd, refusal(m, 400, "Bad Request", key))
                    return
                }
                a.channels[number] = peer.toPeerKey()
                a.numbers[peer.toPeerKey()] = number
                a.permissions[peer.ip.toString()] = now + permissionLifetime.inWholeNanoseconds
                channelsBound++
            }
        }
        ok.addMessageIntegrity(key)
        outs += Out(client, serverEnd, ok.encode())
    }

    private fun drop(a: Alloc) {
        allocs.remove(a.client)
        byRelay.remove(a.relayEnd)
        free.addLast(a.relayEnd)
    }

    override fun onReady(
        peer: PeerKey,
        on: PeerKey,
        info: LinkInfo,
        now: Nanos,
    ) = Unit

    override fun onCut(
        from: PeerKey,
        on: PeerKey,
        now: Nanos,
    ) = Unit

    override fun onPeerRefused(
        peer: PeerKey,
        on: PeerKey,
        why: DatagramRefusal.PeerRefusal,
        now: Nanos,
    ) = Unit

    override fun onLinkLost(
        on: PeerKey,
        why: DatagramRefusal.LinkRefusal,
        now: Nanos,
    ) = Unit

    override fun onFlush(
        out: DatagramOutlet,
        now: Nanos,
    ): DatagramWake {
        this.now = now.raw
        for (a in allocs.values.filter { it.expires <= now.raw }) drop(a)
        val it = outs.iterator()
        while (it.hasNext()) {
            val o = it.next()
            if (out.put(o.to, o.from, o.bytes) == Put.Full) break
            o.bytes.freeIfNeeded()
            it.remove()
        }
        var wake = if (outs.isEmpty()) DatagramWake.Idle else DatagramWake.at(now)
        for (a in allocs.values) wake = wake.earlier(DatagramWake.at(Nanos(a.expires)))
        return wake
    }

    private companion object {
        const val CHANNEL_HEADER = 4
    }
}

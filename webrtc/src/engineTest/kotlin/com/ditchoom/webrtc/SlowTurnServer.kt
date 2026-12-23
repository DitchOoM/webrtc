package com.ditchoom.webrtc

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.datagram.Arrived
import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramOutlet
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.DatagramWake
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import com.ditchoom.webrtc.stun.RawAttribute
import com.ditchoom.webrtc.stun.StunAttributeType
import com.ditchoom.webrtc.stun.StunClass
import com.ditchoom.webrtc.stun.StunDecodeResult
import com.ditchoom.webrtc.stun.StunMessage
import com.ditchoom.webrtc.stun.StunMessageBuilder
import com.ditchoom.webrtc.stun.StunMethod
import com.ditchoom.webrtc.stun.TransportAddress
import com.ditchoom.webrtc.stun.asLifetimeSeconds
import com.ditchoom.webrtc.stun.ofLifetime
import com.ditchoom.webrtc.stun.toPeerKey

private class TurnAnswer(
    val to: PeerKey,
    val dueNanos: Long,
    val bytes: ReadBuffer,
    val then: () -> Unit,
)

/** A TURN server on [at]: answers an Allocate [answerAfterMillis] after its first request, and a Refresh at once. */
internal class SlowTurnServer(
    private val at: TransportAddress,
    private val answerAfterMillis: Long,
) : DatagramMachine {
    private val answers = ArrayList<TurnAnswer>()
    private val asked = HashSet<PeerKey>()
    var granted = 0
    var returned = 0

    val live: Int get() = granted - returned

    override fun onDatagram(
        d: Arrived,
        now: Nanos,
    ) {
        val from = d.from
        val payload = d.payload
        val request = (StunMessage.decode(payload) as? StunDecodeResult.Success)?.message ?: return
        val method = request.messageType.method
        val id = request.transactionId
        val reply = StunMessageBuilder.of(StunClass.SuccessResponse, method, id)
        if (method == StunMethod.Allocate && asked.add(from)) {
            val relayed = TransportAddress(at.ip, (50_000 + asked.size).toUShort())
            reply.add(RawAttribute.ofXorAddress(StunAttributeType.XorRelayedAddress, relayed, id))
            reply.add(RawAttribute.ofLifetime(600u))
            answers += TurnAnswer(from, now.raw + answerAfterMillis * 1_000_000, reply.encode()) { granted++ }
        } else if (method == StunMethod.Refresh) {
            val given = request.firstOrNull(StunAttributeType.Lifetime)?.asLifetimeSeconds() == 0u
            answers += TurnAnswer(from, now.raw, reply.encode()) { if (given) returned++ }
        }
        request.release()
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
        var wake = DatagramWake.Idle
        for (answer in answers.toList()) {
            if (answer.dueNanos > now.raw) {
                wake = wake.earlier(DatagramWake.at(Nanos(answer.dueNanos)))
            } else if (out.put(answer.to, at.toPeerKey(), answer.bytes) == Put.Taken) {
                answers -= answer
                answer.then()
                answer.bytes.freeIfNeeded()
            }
        }
        return wake
    }
}

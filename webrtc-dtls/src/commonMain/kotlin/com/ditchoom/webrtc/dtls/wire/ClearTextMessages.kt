@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.dtls.wire

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.freeIfNeeded
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** When and in which record something came. */
internal class Arrival(
    val record: Long,
    val at: Instant,
    /** How often our timer had fired. */
    val round: Int,
)

/** A handshake message that came in clear text, for the first time with [first]. */
internal class Said(
    val message: HandshakeMessage,
    val first: Arrival,
) {
    /** When it came last. */
    var last: Arrival = first
        private set

    /** Whether the peer has said it twice. Damage does not repeat, and what the network doubles is the same record. */
    var isRepeated = false
        private set

    fun again(arrival: Arrival) {
        if (arrival.record != first.record) isRepeated = true
        last = arrival
    }
}

/** What a fragment of a clear-text message brought. */
internal sealed interface Heard {
    /** The message is not whole, or does not parse. */
    data object Nothing : Heard

    /** [said] has a content that is not kept under its number yet. */
    class ForTheFirstTime(
        val said: Said,
    ) : Heard

    class Again(
        val said: Said,
    ) : Heard
}

/**
 * The handshake messages that came in clear text. Nobody has authenticated them, so one number can have come with several contents: the
 * peer's, and those of copies that were damaged on the way. Up to [perNumber] that [parses] are kept. When there is no room, the
 * one that is least likely the peer's gives way ([User.order]), unless all of them must stay. The bodies belong to this until [close].
 *
 * A handshake holds [MAX_BYTES] of whole messages here and as much of unfinished ones, beside [HeldRecords]. A server has that for each of three first
 * hellos and once more for the hellos: 320 KiB by these limits, and 199 KiB were measured with every room filled.
 */
internal class ClearTextMessages(
    factory: BufferFactory,
    private val perNumber: Int = 8,
    private val parses: (HandshakeMessage) -> Boolean,
) {
    /** Whoever uses the messages. */
    interface User {
        /** The greater one is more likely the peer's. */
        val order: Comparator<Said>

        /** Whether the peer may be content with what we answered to [said], so that it will not say it again. */
        fun mustStay(said: Said): Boolean

        /** [said] makes room; nothing may refer to it afterwards. */
        fun giveUp(said: Said)
    }

    private val reassembler = HandshakeReassembler(factory, DeliveryOrder.AsTheyComplete, LIMITS)
    private val kept = ArrayList<Said>()

    fun offer(
        fragment: HandshakeFragment,
        arrival: Arrival,
        user: User,
    ): Heard {
        var heard: Heard = Heard.Nothing
        reassembler.offer(fragment) { heard = take(it, arrival, user) }
        return heard
    }

    fun numbered(number: Int): List<Said> = kept.filter { it.message.messageSeq == number }

    /** Counts [fragment] as a repetition of what is kept, if it is a part of it, and keeps nothing new. */
    fun note(
        fragment: HandshakeFragment,
        arrival: Arrival,
    ) {
        for (said in numbered(fragment.messageSeq)) if (said.message.contains(fragment)) said.again(arrival)
    }

    private fun HandshakeMessage.contains(part: HandshakeFragment): Boolean =
        msgType == part.msgType &&
            length == part.length &&
            (0 until part.fragmentLength).all { body.u8(part.fragmentOffset + it) == part.fragmentBody.u8(it) }

    private fun take(
        message: HandshakeMessage,
        arrival: Arrival,
        user: User,
    ): Heard {
        val same = numbered(message.messageSeq)
        val known = same.firstOrNull { it.message.says(message) }
        if (known == null && parses(message)) {
            var hasRoom = same.size < perNumber || makeRoom(same, user)
            while (hasRoom && kept.sumOf { it.message.length } + message.length > MAX_BYTES) hasRoom = makeRoom(kept, user)
            if (hasRoom) return Heard.ForTheFirstTime(Said(message, arrival).also { kept += it })
        }
        message.body.freeIfNeeded()
        if (known == null) return Heard.Nothing
        known.again(arrival)
        return Heard.Again(known)
    }

    /** Whether there is room now. */
    private fun makeRoom(
        among: List<Said>,
        user: User,
    ): Boolean {
        val said = among.filterNot(user::mustStay).minWithOrNull(user.order) ?: return false
        user.giveUp(said)
        kept -= said
        said.message.body.freeIfNeeded()
        return true
    }

    private fun HandshakeMessage.says(other: HandshakeMessage): Boolean =
        msgType == other.msgType && length == other.length && (0 until length).all { body.u8(it) == other.body.u8(it) }

    fun close() {
        reassembler.close()
        for (said in kept) said.message.body.freeIfNeeded()
        kept.clear()
    }

    companion object {
        const val MAX_BYTES = 32 * 1024
        private val LIMITS = ReassemblyLimits(maxMessageBytes = MAX_BYTES, maxPendingBytes = MAX_BYTES, maxPendingMessages = 8)
    }
}

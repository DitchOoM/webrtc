package com.ditchoom.webrtc.ice

import com.ditchoom.webrtc.stun.EntropyRandom
import com.ditchoom.webrtc.stun.TransactionId
import kotlin.jvm.JvmInline
import kotlin.random.Random

/**
 * The ICE role (RFC 8445 §6.1). Exactly one agent is **controlling** — it decides which valid pair is
 * nominated for use — and the other is **controlled**. In JSEP the offerer is controlling. A role is a
 * closed, dataless pair, so an enum (DESIGN_PRINCIPLES §3).
 */
@InternalIceApi
public enum class IceRole {
    Controlling,
    Controlled,
    ;

    public val opposite: IceRole get() = if (this == Controlling) Controlled else Controlling
}

/**
 * The 64-bit ICE **tie-breaker** (RFC 8445 §5.2) an agent picks at start-up and carries in every check
 * as ICE-CONTROLLING / ICE-CONTROLLED. When both agents believe they hold the same role (a role
 * conflict, §7.3.1.1), the agent with the **larger** tie-breaker ends up **controlling** (it keeps the
 * role if already controlling, or switches to it if controlled); the smaller ends up controlled.
 * Wrapped so it is never a bare `Long` (it is compared as **unsigned**, which a bare `Long` would get wrong).
 */
@JvmInline
internal value class TieBreaker(
    public val value: Long,
) {
    /** Unsigned comparison, per RFC 8445 §7.3.1.1 (the tie-breaker is an unsigned 64-bit number). */
    public operator fun compareTo(other: TieBreaker): Int = value.toULong().compareTo(other.value.toULong())

    public companion object {
        /** A fresh tie-breaker from the agent's random source. */
        internal fun random(random: Random): TieBreaker = TieBreaker(random.nextLong())
    }
}

/**
 * ICE short-term credentials (RFC 8445 §5.3): the username fragment and password an agent advertises,
 * against which a peer's connectivity checks are authenticated. Generated from injected entropy so a
 * test replays the exact ufrag/pwd (directive #2).
 */
@InternalIceApi
public data class IceCredentials(
    public val ufrag: Ufrag,
    public val password: IcePassword,
) {
    @InternalIceApi
    public companion object {
        // RFC 8445 §5.3: ufrag >= 4 chars, pwd >= 22 chars, drawn from the ICE-char set (RFC 3986
        // unreserved plus '+' and '/'). These are the minimum lengths; longer is fine. The ufrag is longer, because a port that many sessions
        // share knows them by it: of 1,000 with the least length two would be the same in 3 cases of 100, and with this one in 1 of 500 million.
        private const val UFRAG_LENGTH = 8
        private const val PASSWORD_LENGTH = 24
        private const val ICE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        /** Fresh credentials from the agent's random source. */
        internal fun random(random: Random): IceCredentials =
            IceCredentials(
                ufrag = Ufrag(randomUfrag(random)),
                password = IcePassword(randomIceString(random, PASSWORD_LENGTH)),
            )

        /** Two characters of each number that is drawn. */
        private fun randomUfrag(random: Random): String =
            buildString(UFRAG_LENGTH) {
                repeat(UFRAG_LENGTH / 2) {
                    val two = random.nextInt(ICE_CHARS.length * ICE_CHARS.length)
                    append(ICE_CHARS[two / ICE_CHARS.length]).append(ICE_CHARS[two % ICE_CHARS.length])
                }
            }

        private fun randomIceString(
            random: Random,
            length: Int,
        ): String = buildString(length) { repeat(length) { append(ICE_CHARS[random.nextInt(ICE_CHARS.length)]) } }
    }
}

/**
 * The credentials of an ICE generation of ours that may not have begun: what a description announces before it is applied. Only
 * [fresh] makes one, from the platform's cryptographic source.
 */
@InternalIceApi
public class IceGeneration internal constructor(
    public val credentials: IceCredentials,
) {
    @InternalIceApi
    public companion object {
        public fun fresh(): IceGeneration = random(EntropyRandom())

        internal fun random(random: Random): IceGeneration = IceGeneration(IceCredentials.random(random))
    }
}

/** A fresh transaction id from this module's own random source. */
internal fun transactionId(random: Random): TransactionId =
    TransactionId(random.nextInt().toUInt(), random.nextInt().toUInt(), random.nextInt().toUInt())

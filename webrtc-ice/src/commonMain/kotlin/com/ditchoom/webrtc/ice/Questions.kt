@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.ice

import com.ditchoom.transport.network.Patience
import com.ditchoom.transport.network.RouteSilence
import com.ditchoom.transport.network.SilenceLimit
import com.ditchoom.transport.network.SilentAt
import com.ditchoom.webrtc.stun.TransactionId
import com.ditchoom.webrtc.stun.toNanos
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** What speaks for the pair in use or against it, or asks for it. None of it proves anything: it only has the pair asked at once ([IceEvent.Sign]). */
@InternalIceApi
public enum class PathSign {
    /** The addresses of this host are others now. Whether that is good or bad for the pair is not known, so it is asked in any case. */
    NetworkMoved,

    /** The system has a network again, or a better one, and the addresses may be the same. */
    NetworkBetter,

    /** The system took a datagram for the peer, after it had refused one. */
    SendWorks,

    /** Something came from the peer's address over the pair. Who sent it is not verified. */
    PeerHeard,

    /** The application has something to send. */
    AppSends,

    /** What was sent to the peer has not been acknowledged in time. It speaks against the pair, unlike the others, and asks once. */
    DataUnanswered,
}

/** Ordinary checks of a pair are [space] apart, whatever they are for (RFC 8445 section 14.3 has 500 ms as the least). It stays with the pair. */
internal class CheckBudget(
    val space: Duration,
) {
    private var free = Instant.DISTANT_PAST

    fun next(now: Instant): Instant = maxOf(now, free)

    fun take(now: Instant) {
        free = now + space
    }
}

/**
 * What the pair in use is asked beside the checks for consent: ordinary connectivity checks, each a transaction of its own, so that any answer says
 * which question it is to.
 *
 * No standard says in so many words that this may be done. RFC 7675 section 5.1 keeps the checks for consent at least four seconds apart, and these
 * leave that clock alone; the same section permits connectivity checks "that are paced", without naming this use of them. It rests on what others do
 * with a pair in use that is silent: libwebrtc checks a weak one every 0.9 seconds, and Pion checks every 2 seconds always.
 *
 * A healthy pair is asked nothing. When a check for consent is not answered in time, or something speaks against the pair, it is asked, and again after
 * pauses of 0.5, 1, 2, 2 ... seconds (RFC 8489 section 6.2.1; the next one would be 4 seconds, which the consent clock has) until it answers. The
 * pauses after the first of 2 seconds are 0.8 to 1.2 times as long, so that sessions which lost their network together do not go on asking together. A
 * [sign] has it asked at once and starts the pauses again. All of them share one time, [Plan], and one [budget]: however many signs come, two
 * questions are never closer than [CheckBudget.space].
 */
internal class Questions(
    private val budget: CheckBudget,
    private val jitter: Jitter,
) {
    private sealed interface Plan {
        /** Nothing is owed. */
        data object Rest : Plan

        sealed interface Timed : Plan {
            val time: Instant
        }

        /** A check for consent is out, and has until [time] for its answer. */
        class Due(
            override val time: Instant,
        ) : Timed

        /** The pair is silent, and asked again at [time]; [pauses] of them have passed. */
        class Ask(
            override val time: Instant,
            val pauses: Int,
        ) : Timed
    }

    /** When something of one kind came last in this silence. */
    private sealed interface Seen {
        data object Never : Seen

        class At(
            val time: Instant,
        ) : Seen
    }

    private var plan: Plan = Plan.Rest

    /** When the silence that stands began. */
    private var began: Seen = Seen.Never
    private val open = LinkedHashMap<TransactionId, Instant>()

    /** The questions that went out in time and have no answer. */
    private val route = RouteSilence(SilenceLimit(ENOUGH, budget.space, Patience.None))
    private var peer: Seen = Seen.Never
    private var app: Seen = Seen.Never

    /** Whether an answer is overdue. Read for every datagram and every send. */
    val isSilent: Boolean get() = plan is Plan.Ask

    val hasOpen: Boolean get() = open.isNotEmpty()

    /** When the next one is to go out, or null when none is. */
    fun nextAt(): Instant? = (plan as? Plan.Timed)?.time

    fun isDue(now: Instant): Boolean = (plan as? Plan.Timed)?.let { it.time <= now } == true

    /** Whether nobody was there to ask when it was time: the process was stopped, or the device slept. */
    fun wasMissed(now: Instant): Boolean = (plan as? Plan.Timed)?.let { now - it.time >= budget.space } == true

    fun askedForConsent(
        now: Instant,
        answerDue: Duration,
    ) {
        if (plan == Plan.Rest) plan = Plan.Due(now + answerDue)
    }

    /** Something speaks against the pair: it is asked, unless it is being asked already. */
    fun doubt(now: Instant) {
        if (!isSilent) sign(now)
    }

    fun sign(now: Instant) {
        begins(now)
        plan = Plan.Ask(budget.next(now), pauses = 0)
    }

    /** The first in a silence is a sign, and after that each that ends a pause: a stream of them is one. */
    fun peerHeard(now: Instant) {
        if (!isSilent) return
        val isNews = isNews(peer, now)
        peer = Seen.At(now)
        if (isNews) sign(now)
    }

    /** As [peerHeard]. */
    fun appSends(now: Instant) {
        if (!isSilent) return
        val isNews = isNews(app, now)
        app = Seen.At(now)
        if (isNews) sign(now)
    }

    private fun isNews(
        before: Seen,
        now: Instant,
    ): Boolean =
        when (before) {
            Seen.Never -> true
            is Seen.At -> now - before.time > pause(maxOf(0, ((plan as? Plan.Ask)?.pauses ?: 0) - 1))
        }

    private fun pause(number: Int): Duration = budget.space * (1 shl minOf(number, LONGEST))

    /** The question [id] goes out now. */
    fun ask(
        id: TransactionId,
        now: Instant,
    ) {
        while (open.size >= MOST_OPEN) open.remove(open.keys.first())
        open[id] = now
        budget.take(now)
        asked(now)
    }

    /** A question goes out now, or a check for consent that is as good. */
    fun asked(now: Instant) {
        val before = plan
        begins(now)
        val pauses = if (before is Plan.Ask && !wasMissed(now)) before.pauses else 0
        val stretch = if (pauses > LONGEST) LEAST_JITTER + jitter.next() * JITTER else 1.0
        plan = Plan.Ask(now + pause(pauses) * stretch, minOf(pauses + 1, LONGEST + 1))
        route.asked(now.toNanos())
    }

    /** Before [plan] is another one. A process that was stopped heard nobody, so what was silent before that is silent anew. */
    private fun begins(now: Instant) {
        if (wasMissed(now)) {
            route.forget()
            began = Seen.At(now)
        } else if (!isSilent) {
            began = Seen.At(now)
        }
    }

    /** When the silence that stands began, or null when the pair owes nothing. */
    fun silentSince(): Instant? = if (isSilent) (began as? Seen.At)?.time else null

    fun sentAt(id: TransactionId): Instant? = open[id]

    /** The pair has answered. What was asked is over; the [budget] is not. */
    fun answered() {
        plan = Plan.Rest
        open.clear()
        route.forget()
        peer = Seen.Never
        app = Seen.Never
    }

    /** Something came over the pair, whoever sent it. */
    fun heard() = route.forget()

    /**
     * From when on the pair counts as silent, if nothing is heard before: when [ENOUGH] questions had their time for an answer, and not before
     * that is so without any sign, however close signs have brought them. Only questions that went out in time count, and not a length of time: a
     * process that was stopped finds that much time has passed, in which it asked nothing and listened to nothing. Where an answer takes longer than
     * that, the first question has [answerDue] for its own.
     */
    fun silentAt(answerDue: Duration): SilentAt = route.silentAt(maxOf(budget.space * SPACES_UNTIL_SILENT, answerDue))

    private companion object {
        /** The pause of this number is the longest: 2 seconds. */
        const val LONGEST = 2

        const val ENOUGH = 4L

        /** The fourth question goes out 0.5 + 1 + 2 seconds after the first and has half a second for its answer. */
        const val SPACES_UNTIL_SILENT = 8

        const val LEAST_JITTER = 0.8
        const val JITTER = 0.4

        /** What fits in the 30 seconds of a consent. */
        const val MOST_OPEN = 64
    }
}

package com.ditchoom.webrtc

import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** A description of ours with candidates in it, from [PeerConnection.setLocalDescriptionWithCandidates]. It has been applied, and goes to the peer. */
public sealed interface GatheredDescription {
    public val description: Description

    /** Every candidate there is is in it. */
    public class Complete internal constructor(
        override val description: Description,
    ) : GatheredDescription {
        override fun equals(other: Any?): Boolean = other is Complete && other.description == description

        override fun hashCode(): Int = description.hashCode()

        override fun toString(): String = "Complete(description=$description)"
    }

    /**
     * It has the candidates that were there when the time was over, or when the caller was cancelled. The peer may still reach this side by one of
     * them, or by its own; a server that was too slow is missing. The others come through [PeerConnection.localIceCandidates].
     */
    public class Partial internal constructor(
        override val description: Description,
    ) : GatheredDescription {
        override fun equals(other: Any?): Boolean = other is Partial && other.description == description

        override fun hashCode(): Int = description.hashCode()

        override fun toString(): String = "Partial(description=$description)"
    }
}

/** One thing trickled, with the ufrag of its ICE generation: empty where a browser did not say. */
internal class GatheredTrickle(
    val ufrag: String,
    val trickle: IceTrickle,
)

/** [applied] with what [gathered] has of its generation, once that is all or [patience] is over. */
internal suspend fun PeerConnection.withCandidates(
    applied: Description,
    patience: Duration,
    gathered: StateFlow<List<GatheredTrickle>>,
): Outcome<GatheredDescription, Ended> {
    val ufrag = ufragOf(applied.sdp)

    fun ofThisOne(all: List<GatheredTrickle>) = all.filter { it.ufrag == ufrag || it.ufrag.isEmpty() }.map { it.trickle }

    fun isAll(all: List<GatheredTrickle>) = ofThisOne(all).any { it is IceTrickle.EndOfCandidates }

    fun isOver(state: PeerConnectionState) = state is PeerConnectionState.Failed || state is PeerConnectionState.Closed

    try {
        withTimeoutOrNull(patience) { combine(gathered, connectionState) { all, state -> isAll(all) || isOver(state) }.first { it } }
    } catch (_: CancellationException) {
        // The description is applied, and only this call knows its text: a caller that was cancelled gets what there is.
    }
    val state = connectionState.value
    if (isOver(state)) return Outcome.failed(Ended(state.end()))
    val all = gathered.value
    val description =
        Description.of(
            applied.type,
            written(applied.sdp, ofThisOne(all).filterIsInstance<IceTrickle.Candidate>(), isAll(all)),
        )
    return Outcome.ok(if (isAll(all)) GatheredDescription.Complete(description) else GatheredDescription.Partial(description))
}

private fun ufragOf(sdp: String): String =
    sdp
        .lineSequence()
        .firstOrNull { it.startsWith(UFRAG) }
        ?.removePrefix(UFRAG)
        ?.trim()
        .orEmpty()

/** [sdp] with each candidate at the end of its section. A browser may have written some of them in already. */
private fun written(
    sdp: String,
    candidates: List<IceTrickle.Candidate>,
    complete: Boolean,
): String {
    val sections = sectionsOf(sdp)
    for (candidate in candidates) {
        val section =
            when (val wanted = candidate.section) {
                is MediaSection.ByMid -> sections.drop(1).firstOrNull { "a=mid:${wanted.mid.value}" in it }
                is MediaSection.ByIndex -> sections.getOrNull(wanted.index + 1)
            } ?: continue
        val line = "a=${candidate.line}"
        if (line !in section) section += line
    }
    if (complete) {
        for (section in sections.drop(1)) if (END !in section && section.any { it.startsWith("a=candidate:") }) section += END
    }
    return sections.flatten().joinToString("") { "$it\r\n" }
}

/** The lines before the first `m=` line, and then those of each section. */
private fun sectionsOf(sdp: String): List<MutableList<String>> {
    val sections = arrayListOf(ArrayList<String>())
    for (line in sdp.lineSequence()) {
        if (line.isEmpty()) continue
        if (line.startsWith("m=")) sections += ArrayList<String>()
        sections.last() += line
    }
    return sections
}

private const val UFRAG = "a=ice-ufrag:"
private const val END = "a=end-of-candidates"

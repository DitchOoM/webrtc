package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * [setLocalDescription][RtcPeerConnection.setLocalDescription] for signalling that carries one offer and one answer and nothing else: waits
 * until the candidates have been gathered, and returns the description with all of them in it.
 *
 * ```
 * val answer = http.post(pc.setLocalDescriptionAndGather())
 * pc.setRemoteDescription(answer)
 * ```
 *
 * It takes the candidates out of [localIceCandidates][RtcPeerConnection.localIceCandidates], so an application uses this or trickles, and not
 * both. Trickling connects sooner. When the description begins no new ICE generation, the peer has its candidates already, and this returns
 * at once.
 *
 * @param patience how long to wait. A STUN or TURN server that does not answer would take half a minute; what there is by then is returned.
 * @throws WebRtcException as [setLocalDescription][RtcPeerConnection.setLocalDescription], and when the connection ends while it waits.
 */
public suspend fun RtcPeerConnection.setLocalDescriptionAndGather(patience: Duration = 5.seconds): Description {
    val before = negotiation.value.lastLocal?.let { ufragOf(it.sdp) }
    val applied = setLocalDescription()
    val ufrag = ufragOf(applied.sdp)
    if (ufrag == before) return applied
    return Description.of(applied.type, withCandidates(applied.sdp, gather(ufrag, patience)))
}

private class Gathered(
    val candidates: List<IceTrickle.Candidate>,
    val end: End,
) {
    enum class End { Reached, NotWaitedFor }
}

private suspend fun RtcPeerConnection.gather(
    ufrag: String,
    patience: Duration,
): Gathered =
    coroutineScope {
        val waited = launch { delay(patience) }
        val candidates = ArrayList<IceTrickle.Candidate>()
        var end: Gathered.End? = null
        while (end == null) {
            end =
                select<Gathered.End?> {
                    localIceCandidates.onReceiveCatching { received ->
                        val told = received.getOrNull() ?: throw WebRtcException(untilOver().kind())
                        when {
                            !told.generation.mayBe(ufrag) -> null // left over from a generation before
                            told is IceTrickle.Candidate -> null.also { candidates += told }
                            else -> Gathered.End.Reached
                        }
                    }
                    waited.onJoin { Gathered.End.NotWaitedFor }
                }
        }
        waited.cancel()
        Gathered(candidates, end)
    }

private suspend fun RtcPeerConnection.untilOver(): ConnectionEnd =
    connectionState.first { it is PeerConnectionState.Failed || it is PeerConnectionState.Closed }.end()

private fun CandidateGeneration.mayBe(ufrag: String): Boolean =
    when (this) {
        is CandidateGeneration.Tagged -> this.ufrag.value == ufrag
        CandidateGeneration.Untagged -> true
    }

private fun ufragOf(sdp: String): String =
    sdp
        .lineSequence()
        .firstOrNull { it.startsWith(UFRAG) }
        ?.removePrefix(UFRAG)
        ?.trim()
        .orEmpty()

/** [sdp] with each candidate at the end of its section. A browser may have written some of them in already. */
private fun withCandidates(
    sdp: String,
    gathered: Gathered,
): String {
    val sections = sectionsOf(sdp)
    for (candidate in gathered.candidates) {
        val section =
            when (val wanted = candidate.section) {
                is MediaSection.ByMid -> sections.drop(1).firstOrNull { "a=mid:${wanted.mid.value}" in it }
                is MediaSection.ByIndex -> sections.getOrNull(wanted.index + 1)
            } ?: continue
        val line = "a=${candidate.line}"
        if (line !in section) section += line
    }
    if (gathered.end == Gathered.End.Reached) {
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

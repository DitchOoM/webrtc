package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.CandidateParse
import com.ditchoom.webrtc.ice.MAX_HELD_CANDIDATES
import com.ditchoom.webrtc.ice.Ufrag

/**
 * A signalled candidate of the peer's and the ICE generation it is for (RFC 8838 section 3.1). One that waits is replayed with the
 * generation it came with, not with whichever is current by then.
 */
internal class RemoteCandidate(
    val line: String,
    val parsed: CandidateParse,
    val generation: CandidateGeneration,
) {
    fun mayBelongTo(ufrag: Ufrag): Boolean =
        when (generation) {
            CandidateGeneration.Untagged -> true
            is CandidateGeneration.Tagged -> generation.ufrag == ufrag
        }
}

/** One that came by itself, and so says which section it is for. */
internal class TrickledCandidate(
    val section: MediaSection,
    val candidate: RemoteCandidate,
)

/**
 * Candidates of the peer's that wait for a description to be applied. The peer decides how many it sends, so the newest
 * [MAX_HELD_CANDIDATES] are kept and each older one goes to [dropped].
 */
internal class HeldCandidates(
    private val dropped: (TrickledCandidate) -> Unit,
) {
    private val held = ArrayDeque<TrickledCandidate>()

    fun hold(candidate: TrickledCandidate) {
        if (held.size == MAX_HELD_CANDIDATES) dropped(held.removeFirst())
        held.addLast(candidate)
    }

    /** Hands every one to [use], oldest first, and keeps none. */
    fun release(use: (TrickledCandidate) -> Unit) {
        while (held.isNotEmpty()) use(held.removeFirst())
    }
}

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidateGeneration
import com.ditchoom.webrtc.ice.Ufrag
import com.ditchoom.webrtc.sdp.Mid

/** What one side trickles to the other (RFC 8838): a candidate, or that there are no more (W3C `RTCIceCandidateInit`). */
public sealed interface IceTrickle {
    /**
     * The ICE generation it belongs to, by its ufrag (W3C `usernameFragment`). It is what lets one that crosses a restart on its way be put
     * where it belongs. [CandidateGeneration.Untagged] when the signalling does not say; then the line is asked, and if that does not say
     * either, it is the current generation's.
     */
    public val generation: CandidateGeneration

    /** One candidate. */
    public class Candidate(
        /** The `candidate:` line (RFC 8839 section 5.1). */
        public val line: String,
        /** The section of the description it is for. */
        public val section: MediaSection,
        override val generation: CandidateGeneration,
    ) : IceTrickle {
        override fun equals(other: Any?): Boolean =
            other is Candidate && other.line == line && other.section == section && other.generation == generation

        override fun hashCode(): Int = (line.hashCode() * 31 + section.hashCode()) * 31 + generation.hashCode()

        override fun toString(): String = "Candidate(line=$line, section=$section, generation=$generation)"
    }

    /** The side that says this has no more candidates in [generation] (RFC 8838 section 13). */
    public class EndOfCandidates(
        override val generation: CandidateGeneration,
    ) : IceTrickle {
        override fun equals(other: Any?): Boolean = other is EndOfCandidates && other.generation == generation

        override fun hashCode(): Int = generation.hashCode()

        override fun toString(): String = "EndOfCandidates(generation=$generation)"
    }
}

/** An `m=` section of a description, named the way the signalling names it. */
public sealed interface MediaSection {
    /** By its `a=mid` (W3C `sdpMid`). */
    public class ByMid(
        public val mid: Mid,
    ) : MediaSection {
        override fun equals(other: Any?): Boolean = other is ByMid && other.mid == mid

        override fun hashCode(): Int = mid.hashCode()

        override fun toString(): String = "ByMid(mid=$mid)"
    }

    /**
     * By its place, counted from 0 (W3C `sdpMLineIndex`).
     *
     * @throws WebRtcException of the kind [WebRtcErrorKind.Peer.UnusableCandidate] for a place before that.
     */
    public class ByIndex(
        public val index: Int,
    ) : MediaSection {
        init {
            if (index < 0) throw noSection()
        }

        override fun equals(other: Any?): Boolean = other is ByIndex && other.index == index

        override fun hashCode(): Int = index

        override fun toString(): String = "ByIndex(index=$index)"
    }
}

/**
 * An [IceTrickle] as the four fields a browser's `JSON.stringify(event.candidate)` writes and `addIceCandidate` reads (W3C
 * `RTCIceCandidateInit`). The names are those of the JSON, and as there each of the last three may be missing.
 *
 * ```
 * signaling.send(candidate.toInit())
 * pc.addIceCandidate(IceCandidateInit(candidate, sdpMid, sdpMLineIndex, usernameFragment).toTrickle())
 * ```
 *
 * @throws WebRtcException of the kind [WebRtcErrorKind.Peer.UnusableCandidate] for a line that names no section, where a browser throws
 *   `TypeError`.
 */
public class IceCandidateInit(
    /** The `candidate:` line. Empty for the end of the candidates. */
    public val candidate: String,
    public val sdpMid: String?,
    public val sdpMLineIndex: Int?,
    public val usernameFragment: String?,
) {
    init {
        if (candidate.isNotEmpty() && sdpMid.isNullOrBlank() && (sdpMLineIndex ?: -1) < 0) throw noSection()
    }

    public fun toTrickle(): IceTrickle =
        iceTrickleOf(candidate, sdpMid.orEmpty().ifBlank { "" }, sdpMLineIndex ?: 0, usernameFragment.orEmpty())

    override fun equals(other: Any?): Boolean =
        other is IceCandidateInit &&
            other.candidate == candidate &&
            other.sdpMid == sdpMid &&
            other.sdpMLineIndex == sdpMLineIndex &&
            other.usernameFragment == usernameFragment

    override fun hashCode(): Int = listOf(candidate, sdpMid, sdpMLineIndex, usernameFragment).hashCode()

    override fun toString(): String =
        "IceCandidateInit(candidate=$candidate, sdpMid=$sdpMid, sdpMLineIndex=$sdpMLineIndex, usernameFragment=$usernameFragment)"
}

/** As a browser writes it. */
public fun IceTrickle.toInit(): IceCandidateInit {
    val ufrag =
        when (val g = generation) {
            is CandidateGeneration.Tagged -> g.ufrag.value
            CandidateGeneration.Untagged -> null
        }
    return when (this) {
        is IceTrickle.EndOfCandidates -> IceCandidateInit("", null, null, ufrag)
        is IceTrickle.Candidate ->
            when (val s = section) {
                is MediaSection.ByMid -> IceCandidateInit(line, s.mid.value, null, ufrag)
                is MediaSection.ByIndex -> IceCandidateInit(line, null, s.index, ufrag)
            }
    }
}

/** A browser's `RTCIceCandidate`, whose [mid] and [ufrag] are empty where it has none. */
internal fun iceTrickleOf(
    line: String,
    mid: String,
    index: Int,
    ufrag: String,
): IceTrickle {
    val generation = if (ufrag.isEmpty()) CandidateGeneration.Untagged else CandidateGeneration.Tagged(Ufrag(ufrag))
    if (line.isEmpty()) return IceTrickle.EndOfCandidates(generation)
    return IceTrickle.Candidate(line, if (mid.isEmpty()) MediaSection.ByIndex(index) else MediaSection.ByMid(Mid(mid)), generation)
}

private fun noSection() = WebRtcException(WebRtcErrorKind.Peer.UnusableCandidate(CandidateRejectReason.NoSection))

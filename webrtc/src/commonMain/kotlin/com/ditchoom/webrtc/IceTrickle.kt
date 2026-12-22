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

    /** By its place, counted from 0 (W3C `sdpMLineIndex`). */
    public class ByIndex(
        public val index: Int,
    ) : MediaSection {
        init {
            require(index >= 0) { "sections are counted from 0, not $index" }
        }

        override fun equals(other: Any?): Boolean = other is ByIndex && other.index == index

        override fun hashCode(): Int = index

        override fun toString(): String = "ByIndex(index=$index)"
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

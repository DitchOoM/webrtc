package com.ditchoom.webrtc

import com.ditchoom.outcome.Outcome
import com.ditchoom.webrtc.sdp.AppliedSdpType
import com.ditchoom.webrtc.sdp.SdpRejectReason
import com.ditchoom.webrtc.sdp.SdpType

/**
 * A session description as it crosses the application's signalling (W3C `RTCSessionDescription`): what it is, and its SDP text. A rollback
 * describes nothing and is a call of its own, [PeerConnection.rollback].
 */
public sealed interface Description {
    public val sdp: String

    /** What it is, as a value. [typeName] is the word for it. */
    public val type: AppliedSdpType

    /** An offer: the first of an exchange. */
    public class Offer(
        override val sdp: String,
    ) : Description {
        override val type: AppliedSdpType get() = AppliedSdpType.Offer

        override fun equals(other: Any?): Boolean = other is Offer && other.sdp == sdp

        override fun hashCode(): Int = sdp.hashCode()

        override fun toString(): String = "Offer(sdp=$sdp)"
    }

    /** The answer that ends an exchange. */
    public class Answer(
        override val sdp: String,
    ) : Description {
        override val type: AppliedSdpType get() = AppliedSdpType.Answer

        /** The same text as an answer that is not the last word: the session begins with it, and an [Answer] is still to come. */
        public fun provisional(): ProvisionalAnswer = ProvisionalAnswer(sdp)

        override fun equals(other: Any?): Boolean = other is Answer && other.sdp == sdp

        override fun hashCode(): Int = sdp.hashCode()

        override fun toString(): String = "Answer(sdp=$sdp)"
    }

    /** An answer another one will follow (RFC 9429 section 4.1.10.1). */
    public class ProvisionalAnswer(
        override val sdp: String,
    ) : Description {
        override val type: AppliedSdpType get() = AppliedSdpType.PrAnswer

        override fun equals(other: Any?): Boolean = other is ProvisionalAnswer && other.sdp == sdp

        override fun hashCode(): Int = sdp.hashCode()

        override fun toString(): String = "ProvisionalAnswer(sdp=$sdp)"
    }

    public companion object {
        /**
         * The description a signalling message carries, from its two texts: [type] is `offer`, `answer` or `pranswer`, as in a browser's
         * `RTCSessionDescription`. [typeName] and [sdp] are the way back.
         *
         * Fails with [UnusableDescription] for any other word. The text itself is read when the description is applied.
         */
        public fun of(
            type: String,
            sdp: String,
        ): Outcome<Description, UnusableDescription> {
            val known =
                SdpType.fromToken(type)?.let { AppliedSdpType.of(it) }
                    ?: return Outcome.failed(UnusableDescription(SdpRejectReason.UnknownDescriptionType(type)))
            return Outcome.ok(of(known, sdp))
        }

        /** The description a signalling message with a type and a text carries. */
        public fun of(
            type: AppliedSdpType,
            sdp: String,
        ): Description =
            when (type) {
                AppliedSdpType.Offer -> Offer(sdp)
                AppliedSdpType.PrAnswer -> ProvisionalAnswer(sdp)
                AppliedSdpType.Answer -> Answer(sdp)
            }
    }
}

/** `offer`, `answer` or `pranswer`: the word for it in signalling and in a browser. */
public val Description.typeName: String get() = type.sdpType.token

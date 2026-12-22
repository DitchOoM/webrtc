package com.ditchoom.webrtc

import com.ditchoom.webrtc.sdp.DescriptionEndpoint
import com.ditchoom.webrtc.sdp.SignalingState

/**
 * Where the exchange of descriptions stands, with the descriptions there are in that state (RFC 9429 section 3.2). It is what a browser
 * spreads over `signalingState` and the six getters from `currentLocalDescription` to `remoteDescription`.
 */
public sealed interface Negotiation {
    public val state: SignalingState

    /** The last exchange that was completed. A rollback leads back to it. */
    public sealed interface Settled {
        public data object Nothing : Settled

        /** [offer] and [answer], the one of the two [offeredBy] made and the other one's. */
        public class Exchange(
            public val offer: Description.Offer,
            public val answer: Description.Answer,
            public val offeredBy: DescriptionEndpoint,
        ) : Settled {
            /** W3C `currentLocalDescription`. */
            public val local: Description get() = if (offeredBy == DescriptionEndpoint.Local) offer else answer

            /** W3C `currentRemoteDescription`. */
            public val remote: Description get() = if (offeredBy == DescriptionEndpoint.Local) answer else offer

            override fun equals(other: Any?): Boolean =
                other is Exchange && other.offer == offer && other.answer == answer && other.offeredBy == offeredBy

            override fun hashCode(): Int = (offer.hashCode() * HASH + answer.hashCode()) * HASH + offeredBy.hashCode()

            override fun toString(): String = "Exchange(offer=$offer, answer=$answer, offeredBy=$offeredBy)"
        }
    }

    /** No offer waits for an answer. */
    public class Stable(
        public val settled: Settled,
    ) : Negotiation {
        override val state: SignalingState get() = SignalingState.Stable

        override fun equals(other: Any?): Boolean = other is Stable && other.settled == settled

        override fun hashCode(): Int = settled.hashCode()

        override fun toString(): String = "Stable(settled=$settled)"
    }

    /** Our [offer] waits for the peer's answer. */
    public class HaveLocalOffer(
        public val offer: Description.Offer,
        public val settled: Settled,
    ) : Negotiation {
        override val state: SignalingState get() = SignalingState.HaveLocalOffer

        override fun equals(other: Any?): Boolean = other is HaveLocalOffer && other.offer == offer && other.settled == settled

        override fun hashCode(): Int = offer.hashCode() * HASH + settled.hashCode()

        override fun toString(): String = "HaveLocalOffer(offer=$offer, settled=$settled)"
    }

    /** The peer's [offer] waits for our answer. */
    public class HaveRemoteOffer(
        public val offer: Description.Offer,
        public val settled: Settled,
    ) : Negotiation {
        override val state: SignalingState get() = SignalingState.HaveRemoteOffer

        override fun equals(other: Any?): Boolean = other is HaveRemoteOffer && other.offer == offer && other.settled == settled

        override fun hashCode(): Int = offer.hashCode() * HASH + settled.hashCode()

        override fun toString(): String = "HaveRemoteOffer(offer=$offer, settled=$settled)"
    }

    /** We have answered the peer's [offer], and our final answer is still to come. */
    public class HaveLocalPrAnswer(
        public val offer: Description.Offer,
        public val answer: Description.ProvisionalAnswer,
        public val settled: Settled,
    ) : Negotiation {
        override val state: SignalingState get() = SignalingState.HaveLocalPrAnswer

        override fun equals(other: Any?): Boolean =
            other is HaveLocalPrAnswer && other.offer == offer && other.answer == answer && other.settled == settled

        override fun hashCode(): Int = (offer.hashCode() * HASH + answer.hashCode()) * HASH + settled.hashCode()

        override fun toString(): String = "HaveLocalPrAnswer(offer=$offer, answer=$answer, settled=$settled)"
    }

    /** The peer has answered our [offer], and its final answer is still to come. */
    public class HaveRemotePrAnswer(
        public val offer: Description.Offer,
        public val answer: Description.ProvisionalAnswer,
        public val settled: Settled,
    ) : Negotiation {
        override val state: SignalingState get() = SignalingState.HaveRemotePrAnswer

        override fun equals(other: Any?): Boolean =
            other is HaveRemotePrAnswer && other.offer == offer && other.answer == answer && other.settled == settled

        override fun hashCode(): Int = (offer.hashCode() * HASH + answer.hashCode()) * HASH + settled.hashCode()

        override fun toString(): String = "HaveRemotePrAnswer(offer=$offer, answer=$answer, settled=$settled)"
    }

    public data object Closed : Negotiation {
        override val state: SignalingState get() = SignalingState.Closed
    }
}

private const val HASH = 31

/** What the completed exchange before the one in progress was. */
internal val Negotiation.settled: Negotiation.Settled
    get() =
        when (this) {
            is Negotiation.Stable -> settled
            is Negotiation.HaveLocalOffer -> settled
            is Negotiation.HaveRemoteOffer -> settled
            is Negotiation.HaveLocalPrAnswer -> settled
            is Negotiation.HaveRemotePrAnswer -> settled
            Negotiation.Closed -> Negotiation.Settled.Nothing
        }

/** The last description of ours that was applied and not taken back, if there is one. */
internal val Negotiation.lastLocal: Description?
    get() =
        when (this) {
            is Negotiation.HaveLocalOffer -> offer
            is Negotiation.HaveLocalPrAnswer -> answer
            is Negotiation.HaveRemotePrAnswer -> offer
            is Negotiation.Stable, is Negotiation.HaveRemoteOffer, Negotiation.Closed ->
                when (val last = settled) {
                    Negotiation.Settled.Nothing -> null
                    is Negotiation.Settled.Exchange -> last.local
                }
        }

/** This, after a [description] was applied that its state allows. One it does not allow changes nothing. */
internal fun Negotiation.after(
    by: DescriptionEndpoint,
    description: Description,
): Negotiation =
    when (description) {
        is Description.Offer ->
            when {
                this == Negotiation.Closed -> this
                by == DescriptionEndpoint.Local -> Negotiation.HaveLocalOffer(description, settled)
                else -> Negotiation.HaveRemoteOffer(description, settled)
            }
        is Description.ProvisionalAnswer ->
            when (this) {
                is Negotiation.HaveLocalOffer -> Negotiation.HaveRemotePrAnswer(offer, description, settled)
                is Negotiation.HaveRemotePrAnswer -> Negotiation.HaveRemotePrAnswer(offer, description, settled)
                is Negotiation.HaveRemoteOffer -> Negotiation.HaveLocalPrAnswer(offer, description, settled)
                is Negotiation.HaveLocalPrAnswer -> Negotiation.HaveLocalPrAnswer(offer, description, settled)
                is Negotiation.Stable, Negotiation.Closed -> this
            }
        is Description.Answer ->
            when (this) {
                is Negotiation.HaveLocalOffer -> exchanged(offer, description, DescriptionEndpoint.Local)
                is Negotiation.HaveRemotePrAnswer -> exchanged(offer, description, DescriptionEndpoint.Local)
                is Negotiation.HaveRemoteOffer -> exchanged(offer, description, DescriptionEndpoint.Remote)
                is Negotiation.HaveLocalPrAnswer -> exchanged(offer, description, DescriptionEndpoint.Remote)
                is Negotiation.Stable, Negotiation.Closed -> this
            }
    }

private fun exchanged(
    offer: Description.Offer,
    answer: Description.Answer,
    offeredBy: DescriptionEndpoint,
) = Negotiation.Stable(Negotiation.Settled.Exchange(offer, answer, offeredBy))

/** The [Negotiation] of a browser's connection, from its `signalingState` and its getters. */
internal fun negotiationOf(
    signalingState: String,
    currentLocal: BrowserText,
    currentRemote: BrowserText,
    pendingLocal: BrowserText,
    pendingRemote: BrowserText,
): Negotiation {
    fun BrowserText.sdp() = (this as? BrowserText.Of)?.sdp.orEmpty()
    val settled =
        when {
            currentLocal !is BrowserText.Of || currentRemote !is BrowserText.Of -> Negotiation.Settled.Nothing
            currentLocal.type == "offer" ->
                Negotiation.Settled.Exchange(
                    Description.Offer(currentLocal.sdp),
                    Description.Answer(currentRemote.sdp),
                    DescriptionEndpoint.Local,
                )
            else ->
                Negotiation.Settled.Exchange(
                    Description.Offer(currentRemote.sdp),
                    Description.Answer(currentLocal.sdp),
                    DescriptionEndpoint.Remote,
                )
        }
    val ourOffer = Description.Offer(pendingLocal.sdp())
    val theirOffer = Description.Offer(pendingRemote.sdp())
    return when (signalingState) {
        "have-local-offer" -> Negotiation.HaveLocalOffer(ourOffer, settled)
        "have-remote-offer" -> Negotiation.HaveRemoteOffer(theirOffer, settled)
        "have-local-pranswer" -> Negotiation.HaveLocalPrAnswer(theirOffer, Description.ProvisionalAnswer(pendingLocal.sdp()), settled)
        "have-remote-pranswer" -> Negotiation.HaveRemotePrAnswer(ourOffer, Description.ProvisionalAnswer(pendingRemote.sdp()), settled)
        "closed" -> Negotiation.Closed
        else -> Negotiation.Stable(settled)
    }
}

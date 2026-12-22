@file:OptIn(ExperimentalTime::class)

package com.ditchoom.webrtc.sdp

import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Which side of the exchange a description came from (`setLocalDescription` vs `setRemoteDescription`). */
public enum class DescriptionEndpoint {
    Local,
    Remote,
}

/**
 * An event fed to a [JsepSession] (sans-io: the app/signaling seam owns I/O; the core owns truth).
 *
 * Applying a description and rolling one back are **different events**, not one event with a nullable
 * argument (issue #77). The old shape could express `SetLocalDescription(SdpType.Rollback, description)`,
 * which the machine answered by silently discarding the description, and `SetLocalDescription(Offer, null)`,
 * which it answered with a runtime `MissingDescription` error that existed only to police a combination the
 * type should never have permitted. Neither is constructible now: an `Apply` carries an [AppliedSdpType]
 * (never rollback) and a non-null description, and a `Rollback` carries nothing because it needs nothing.
 */
@InternalSdpApi
public sealed interface JsepEvent {
    /** Set the **local** description: apply one, or roll the pending offer back (RFC 9429 §4.1.10.2). */
    @InternalSdpApi
    public sealed interface SetLocalDescription : JsepEvent {
        /** Apply a local offer/answer/provisional answer. */
        @InternalSdpApi
        public data class Apply(
            public val type: AppliedSdpType,
            public val description: SessionDescription,
        ) : SetLocalDescription

        /**
         * Discard the pending offer, whichever side made it, and restore the last stable pair: the effect is the same through either call
         * (RFC 9429 §5.7). Carries no description.
         */
        @InternalSdpApi
        public data object Rollback : SetLocalDescription
    }

    /** Set the **remote** description: apply one, or roll the pending offer back. */
    @InternalSdpApi
    public sealed interface SetRemoteDescription : JsepEvent {
        /** Apply a remote offer/answer/provisional answer. */
        @InternalSdpApi
        public data class Apply(
            public val type: AppliedSdpType,
            public val description: SessionDescription,
        ) : SetRemoteDescription

        /** The same as [SetLocalDescription.Rollback]. */
        @InternalSdpApi
        public data object Rollback : SetRemoteDescription
    }

    /** Close the session — every subsequent description event is rejected [JsepError.SessionClosed]. */
    @InternalSdpApi
    public data object Close : JsepEvent
}

/** A side effect / observation emitted from [JsepSession.handle]. */
@InternalSdpApi
public sealed interface JsepOutput {
    /**
     * A description was accepted and is now the effective local/remote description. Its [type] is an
     * [AppliedSdpType]: a rollback applies nothing, so this output is never emitted for one and cannot
     * claim to have been.
     */
    @InternalSdpApi
    public data class DescriptionApplied(
        public val endpoint: DescriptionEndpoint,
        public val type: AppliedSdpType,
    ) : JsepOutput

    /** The signaling state changed (emitted only on an actual change, W3C `signalingstatechange`). */
    @InternalSdpApi
    public data class SignalingStateChanged(
        public val from: SignalingState,
        public val to: SignalingState,
    ) : JsepOutput

    /**
     * A remote offer met our own unanswered one (glare), which was rolled back first, as the W3C's `setRemoteDescription` does. It
     * comes before the outputs of the offer itself.
     */
    @InternalSdpApi
    public data object LocalOfferRolledBack : JsepOutput

    /** The event was rejected; the state is unchanged. The reason is typed, never a string (directive #3). */
    @InternalSdpApi
    public data class Rejected(
        public val error: JsepError,
    ) : JsepOutput
}

/** What [JsepSession.check] says. */
@InternalSdpApi
public sealed interface JsepCheck {
    @InternalSdpApi
    public data object Legal : JsepCheck

    @InternalSdpApi
    public class Refused(
        public val error: JsepError,
    ) : JsepCheck {
        override fun equals(other: Any?): Boolean = other is Refused && other.error == error

        override fun hashCode(): Int = error.hashCode()

        override fun toString(): String = "Refused(error=$error)"
    }
}

/** Why a JSEP event was rejected — a sealed, exhaustive vocabulary (DESIGN_PRINCIPLES §6). */
public sealed interface JsepError {
    /** The (endpoint, type) is not a legal edge out of [from] in the offer/answer table (RFC 8829 §3.5.1). */
    public class InvalidTransition(
        public val from: SignalingState,
        public val endpoint: DescriptionEndpoint,
        public val type: SdpType,
    ) : JsepError {
        override fun equals(other: Any?): Boolean =
            other is InvalidTransition &&
                other.from == from &&
                other.endpoint == endpoint &&
                other.type == type

        override fun hashCode(): Int = listOf(from, endpoint, type).hashCode()

        override fun toString(): String = "InvalidTransition(from=$from, endpoint=$endpoint, type=$type)"
    }

    /** The session is [SignalingState.Closed]. */
    public data object SessionClosed : JsepError

    /**
     * The peer's last description asked for another DTLS association (RFC 8842 §3.1). The one there is is being closed, after which the
     * connection has failed; until then no description is read or written.
     */
    public data object AssociationEnding : JsepError

    /**
     * A local description that this session's `createOffer` or `createAnswer` did not write, or wrote for a state that is over: its ICE
     * credentials or its DTLS role are none it may announce now (RFC 9429 §5.5, W3C `InvalidModificationError`).
     */
    public data object NotOurDescription : JsepError
}

/**
 * The sans-io JSEP offer/answer state machine (RFC 8829). It owns **truth, not I/O**: a pure
 * `handle(event, now): List<Output>` plus [nextDeadline] — no dispatcher, no clock, no socket, no
 * coroutine (DESIGN_PRINCIPLES §6). The app drives it from its signaling seam (the offer/answer values
 * arrive however the app ships them — HTTP, WebSocket, a test script), so the whole exchange replays
 * deterministically under `runTest` virtual time.
 *
 * The offer/answer transition table (RFC 8829 §3.5.1) is enforced in [transitionTo]; an illegal edge
 * is a typed [JsepError.InvalidTransition] output with the state left untouched, never a throw or a
 * silent no-op. The session id in a generated offer's `o=` line comes from the
 * platform's random source; only this module's tests can seed it.
 *
 * [nextDeadline] is always null: JSEP arms no timers of its own (that is the honest single meaning of
 * a null deadline, DESIGN_PRINCIPLES §5). The `now` parameter is part of the uniform core contract and
 * reserved for future time-based signaling (e.g. an ICE-restart backstop).
 */
@InternalSdpApi
public class JsepSession internal constructor(
    private val random: kotlin.random.Random,
    initialState: SignalingState = SignalingState.Stable,
) {
    public constructor(initialState: SignalingState = SignalingState.Stable) : this(EntropyRandom(), initialState)

    public var signalingState: SignalingState = initialState
        private set

    /** The effective local description (the pending one if mid-negotiation, else the stable one), or null. */
    public var localDescription: SessionDescription? = null
        private set

    /** The effective remote description, or null. */
    public var remoteDescription: SessionDescription? = null
        private set

    // The last-stable descriptions (JSEP's `current*Description`, RFC 8829 §4.1.3): the snapshot a
    // rollback restores the effective pair to. Distinct from the effective pair so a re-offer that is
    // then rolled back reverts to the previous stable description, not to null.
    private var currentLocal: SessionDescription? = null
    private var currentRemote: SessionDescription? = null

    /** The stable session id for this session's `o=` lines (RFC 8829 §5.2.1) — from injected entropy. */
    public val sessionId: String = (random.nextLong() and Long.MAX_VALUE).toString()

    private var offerVersion = 0L

    /** JSEP arms no timers — always null (no deadline pending). */
    public fun nextDeadline(): Instant? = null

    public fun handle(
        event: JsepEvent,
        @Suppress("UNUSED_PARAMETER") now: Instant,
    ): List<JsepOutput> =
        when (event) {
            is JsepEvent.SetLocalDescription.Apply -> applyDescription(DescriptionEndpoint.Local, event.type, event.description)
            JsepEvent.SetLocalDescription.Rollback -> rollback(DescriptionEndpoint.Local)
            is JsepEvent.SetRemoteDescription.Apply -> applyDescription(DescriptionEndpoint.Remote, event.type, event.description)
            JsepEvent.SetRemoteDescription.Rollback -> rollback(DescriptionEndpoint.Remote)
            JsepEvent.Close -> close()
        }

    /** Whether a description of this [type] can be applied now, from its type alone, before anybody looks into it (RFC 9429 §5.5 and §5.6). */
    public fun check(
        endpoint: DescriptionEndpoint,
        type: SdpType,
    ): JsepCheck {
        val from = signalingState
        return when {
            from is SignalingState.Closed -> JsepCheck.Refused(JsepError.SessionClosed)
            transitionTo(from, endpoint, type) == null -> JsepCheck.Refused(JsepError.InvalidTransition(from, endpoint, type))
            else -> JsepCheck.Legal
        }
    }

    private fun applyDescription(
        endpoint: DescriptionEndpoint,
        type: AppliedSdpType,
        description: SessionDescription,
    ): List<JsepOutput> =
        onLegalEdge(endpoint, type.sdpType) { to ->
            val glare = signalingState == SignalingState.HaveLocalOffer && to == SignalingState.HaveRemoteOffer
            if (glare) localDescription = currentLocal
            // Commit the description effect before announcing the transition.
            when (endpoint) {
                DescriptionEndpoint.Local -> localDescription = description
                DescriptionEndpoint.Remote -> remoteDescription = description
            }
            val outputs = commit(to, JsepOutput.DescriptionApplied(endpoint, type))
            if (glare) listOf(JsepOutput.LocalOfferRolledBack) + outputs else outputs
        }

    /**
     * Discard the pending offer (RFC 9429 §5.7), through either [endpoint]. It takes no description because there
     * is none to take: rollback restores ALL pending changes to the last stable snapshot — both sides, not
     * just the rolled-back one, and not to null.
     */
    private fun rollback(endpoint: DescriptionEndpoint): List<JsepOutput> =
        onLegalEdge(endpoint, SdpType.Rollback) { to ->
            localDescription = currentLocal
            remoteDescription = currentRemote
            commit(to, applied = null)
        }

    /**
     * The guard both description events share: run [accepted] with the state this event moves to, or
     * reject it typed and leave the state untouched.
     *
     * One function rather than a check in each, because "closed outranks an illegal transition" is a
     * single fact and two copies of it can disagree. Closed is deliberately checked *before* the table
     * rather than left to fall out of it — every edge out of [SignalingState.Closed] is absent from the
     * table anyway, so without this a closed session would blame the transition instead of the close.
     */
    private fun onLegalEdge(
        endpoint: DescriptionEndpoint,
        type: SdpType,
        accepted: (SignalingState) -> List<JsepOutput>,
    ): List<JsepOutput> {
        val refused = check(endpoint, type) as? JsepCheck.Refused
        if (refused != null) return listOf(JsepOutput.Rejected(refused.error))
        return accepted(checkNotNull(transitionTo(signalingState, endpoint, type)))
    }

    /** Publish an accepted event: move to [to], re-baseline on stable, and emit what actually changed. */
    private fun commit(
        to: SignalingState,
        applied: JsepOutput.DescriptionApplied?,
    ): List<JsepOutput> {
        val from = signalingState
        signalingState = to
        // Reaching stable makes the now-applied effective pair the new stable baseline.
        if (to is SignalingState.Stable) {
            currentLocal = localDescription
            currentRemote = remoteDescription
        }
        val outputs = mutableListOf<JsepOutput>()
        if (applied != null) outputs += applied
        if (to != from) outputs += JsepOutput.SignalingStateChanged(from, to)
        return outputs
    }

    private fun close(): List<JsepOutput> {
        val from = signalingState
        if (from is SignalingState.Closed) return emptyList()
        signalingState = SignalingState.Closed
        return listOf(JsepOutput.SignalingStateChanged(from, SignalingState.Closed))
    }

    /**
     * Builds a data-channel offer (RFC 8829 + RFC 8841) stamped with this session's stable [sessionId]
     * and a monotonically increasing session version. This is a **pure generator** — it does not touch
     * signaling state; the caller applies it via [JsepEvent.SetLocalDescription]. The ICE/DTLS
     * parameters in [params] come from those layers (out of scope here); SDP only lays them out.
     */
    public fun createOffer(params: DataChannelParameters): SessionDescription = dataChannelDescription(params, sessionId, offerVersion++)

    /**
     * Builds a data-channel answer to the current [remoteDescription]. The answerer's resolved DTLS
     * role (active/passive) must already be set in [params]; JSEP does not invent it.
     */
    public fun createAnswer(params: DataChannelParameters): SessionDescription = dataChannelDescription(params, sessionId, offerVersion++)

    private companion object {
        /**
         * The offer/answer transition table (RFC 9429 §3.2) as the W3C's WebRTC 1.0 has it, which differs from the RFC in two places: a
         * remote offer rolls back an unanswered local one, and nothing rolls back a provisional answer. null = not a legal edge.
         */
        fun transitionTo(
            from: SignalingState,
            endpoint: DescriptionEndpoint,
            type: SdpType,
        ): SignalingState? =
            when (endpoint) {
                DescriptionEndpoint.Local -> localTransition(from, type)
                DescriptionEndpoint.Remote -> remoteTransition(from, type)
            }

        fun localTransition(
            from: SignalingState,
            type: SdpType,
        ): SignalingState? =
            when (type) {
                SdpType.Offer ->
                    when (from) {
                        SignalingState.Stable, SignalingState.HaveLocalOffer -> SignalingState.HaveLocalOffer
                        else -> null
                    }
                SdpType.Answer ->
                    when (from) {
                        SignalingState.HaveRemoteOffer, SignalingState.HaveLocalPrAnswer -> SignalingState.Stable
                        else -> null
                    }
                SdpType.PrAnswer ->
                    when (from) {
                        SignalingState.HaveRemoteOffer, SignalingState.HaveLocalPrAnswer -> SignalingState.HaveLocalPrAnswer
                        else -> null
                    }
                SdpType.Rollback ->
                    when (from) {
                        SignalingState.HaveLocalOffer, SignalingState.HaveRemoteOffer -> SignalingState.Stable
                        else -> null
                    }
            }

        fun remoteTransition(
            from: SignalingState,
            type: SdpType,
        ): SignalingState? =
            when (type) {
                SdpType.Offer ->
                    when (from) {
                        SignalingState.Stable, SignalingState.HaveLocalOffer, SignalingState.HaveRemoteOffer,
                        -> SignalingState.HaveRemoteOffer
                        else -> null
                    }
                SdpType.Answer ->
                    when (from) {
                        SignalingState.HaveLocalOffer, SignalingState.HaveRemotePrAnswer -> SignalingState.Stable
                        else -> null
                    }
                SdpType.PrAnswer ->
                    when (from) {
                        SignalingState.HaveLocalOffer, SignalingState.HaveRemotePrAnswer -> SignalingState.HaveRemotePrAnswer
                        else -> null
                    }
                SdpType.Rollback ->
                    when (from) {
                        SignalingState.HaveLocalOffer, SignalingState.HaveRemoteOffer -> SignalingState.Stable
                        else -> null
                    }
            }
    }
}

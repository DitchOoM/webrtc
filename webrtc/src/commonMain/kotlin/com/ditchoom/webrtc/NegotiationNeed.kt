package com.ditchoom.webrtc

/**
 * Whether the application has to run an offer/answer round (W3C `negotiationneeded`). A connection cannot do it by itself, because the
 * signalling is not its own.
 *
 * It is a state and not an event: whoever looks late sees it, and many may look. It says [Needed] in stable only, which is when an offer can
 * be made, and again after a rollback for as long as the reason is there.
 *
 * ```
 * pc.negotiationNeeded.collect { if (it is NegotiationNeed.Needed) signaling.send(pc.setLocalDescription()) }
 * ```
 */
public sealed interface NegotiationNeed {
    public data object NotNeeded : NegotiationNeed

    /** An offer is needed. Each time it is needed anew this is another one, so that a slow collector does not take two for one. */
    public class Needed internal constructor(
        public val reasons: Set<Reason>,
    ) : NegotiationNeed {
        override fun toString(): String = "Needed(reasons=$reasons)"
    }

    public enum class Reason {
        /** A data channel was asked for, and there is no session that could carry it. */
        DataChannel,

        /** ICE is to be restarted: [PeerConnection.restartIce], or [IceRestartPolicy.OnNetworkChange]. */
        IceRestart,

        /** The browser asks for it, and does not say why. */
        Platform,
    }
}

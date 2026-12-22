package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.CandidatePair

/**
 * The ICE pair a live session's traffic rides, or an honest statement that this backend does not expose
 * one. It replaces a `CandidatePair?` whose null meant "the browser owns pair selection internally" —
 * a fact about the *backend*, which read at every call site as the far more alarming "there is no pair".
 */
public sealed interface SelectedPath {
    /** The backend selects and owns the pair internally and does not surface it (the browser delegate). */
    public data object Opaque : SelectedPath

    /** The typed [pair] traffic rides (the native stack). */
    public class Known(
        public val pair: CandidatePair,
    ) : SelectedPath {
        override fun equals(other: Any?): Boolean = other is Known && other.pair == pair

        override fun hashCode(): Int = pair.hashCode()

        override fun toString(): String = "Known(pair=$pair)"
    }
}

/**
 * Peer-connection lifecycle (W3C `RTCPeerConnectionState`) as a sealed hierarchy where each state carries
 * exactly the data that is valid in it — and nothing that isn't. There is no `connected: Boolean` +
 * nullable `failureReason` soup that could encode "connected AND failed"; the illegal states are simply
 * unrepresentable (DESIGN §4). [Failed] carries the **typed** [PeerConnectionFailureReason], never a
 * string (directive #3); [WebRtcException] says it in its kind.
 */
public sealed interface PeerConnectionState {
    /** Constructed, no negotiation started (W3C `new`). */
    public data object New : PeerConnectionState

    /** ICE/DTLS/SCTP establishment is in progress (W3C `connecting`). */
    public data object Connecting : PeerConnectionState

    /** The data-channel transport is up over the nominated ICE pair (W3C `connected`), riding [path]. */
    public class Connected(
        public val path: SelectedPath,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is Connected && other.path == path

        override fun hashCode(): Int = path.hashCode()

        override fun toString(): String = "Connected(path=$path)"
    }

    /**
     * An ICE restart (RFC 8445 §9) is in flight and the new generation has not nominated yet. The session
     * is **still usable**: DTLS and SCTP are untouched, every open data channel stays open, and data keeps
     * riding [path] — the pair the outgoing generation nominated. It is a distinct state rather than a
     * flag on [Connected] because "connected, and also mid-restart" is precisely the combination a caller
     * needs to tell apart: the pair underneath is about to change.
     */
    public class Restarting(
        public val path: SelectedPath,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is Restarting && other.path == path

        override fun hashCode(): Int = path.hashCode()

        override fun toString(): String = "Restarting(path=$path)"
    }

    /**
     * Establishment failed or the session was lost with a typed cause (W3C `failed`).
     *
     * Terminal for the *ICE generation*, not always for the session. Where [reason] is
     * [PeerConnectionFailureReason.Ice] — chiefly RFC 7675 §5.1 consent revocation on the selected pair —
     * [RtcPeerConnection.restartIce] is that RFC's own remedy and brings the session back through
     * [Connecting], association and open data channels intact. Any other [reason] is a genuine end: a
     * fresh candidate pair cannot mend a DTLS, SCTP or unattributed failure, and the session stays here.
     */
    public class Failed(
        public val reason: PeerConnectionFailureReason,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is Failed && other.reason == reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Failed(reason=$reason)"
    }

    /** The session was closed in order (W3C `closed`). It says nothing of a session that failed first: that one stays [Failed]. */
    public sealed interface Closed : PeerConnectionState {
        /** By this side. */
        public data object Here : Closed

        /** By the peer. Everything it had sent has arrived. */
        public data object ByPeer : Closed
    }
}

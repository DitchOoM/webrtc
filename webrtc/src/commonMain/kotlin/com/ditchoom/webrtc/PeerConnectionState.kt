package com.ditchoom.webrtc

import com.ditchoom.sansio.Nanos
import com.ditchoom.webrtc.ice.CandidatePair
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark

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

    /** A way to the peer is looked for, or the handshake with it is under way (W3C `connecting`). */
    public data object Connecting : PeerConnectionState

    /**
     * The peer is verified and data goes over [path] in both directions (W3C `connected`). ICE may settle on another path afterwards, which is another
     * `Connected` with that one; a data channel opens a round trip later, and says so itself ([DataChannel.state]).
     */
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
     * needs to tell apart: the pair underneath is about to change. A restart that finds nothing while [path] still answers ends as
     * [Connected] with that path.
     */
    public class Restarting(
        public val path: SelectedPath,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is Restarting && other.path == path

        override fun hashCode(): Int = path.hashCode()

        override fun toString(): String = "Restarting(path=$path)"
    }

    /**
     * The peer does not answer over [path], [since] when it was asked and has not: it was asked at least four times in at least four seconds, longer where its
     * answers usually take longer than that, and nothing at all has come from it. An application can show that now; [Lost] comes only when the 30 seconds of
     * RFC 7675 are over.
     *
     * Nothing is lost yet, and nothing has to be done. The channels stay, what is sent waits and goes out again, and another way is looked for as
     * [WebRtcConfig] says. The first answer or message of the peer's ends it: [Connected] or [Restarting] again, or [Connected] with another path. When the data
     * goes over to a second way that is ready ([SecondRoute][com.ditchoom.webrtc.ice.SecondRoute]) this does not come at all.
     *
     * An application that sends nothing does not bring it about. A connection on which nobody sends asks every four to six seconds, so there it comes
     * 4 to 11 seconds after the way has died. With messages under way it is 4 to 6.
     *
     * In a browser this is its `disconnected`, at the time the browser chooses.
     */
    public class NotAnswering(
        public val path: SelectedPath,
        public val since: TimeMark,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is NotAnswering && other.path == path && other.since == since

        override fun hashCode(): Int = 31 * path.hashCode() + since.hashCode()

        override fun toString(): String = "NotAnswering(path=$path, for ${since.elapsedNow()})"
    }

    /**
     * There is no way to the peer at the moment, for [why]: none was found, or the one there was stopped answering (RFC 7675). The session is
     * not over: its data channels are still there, a send says that it cannot be sent, and [DataChannel.receiveEach] waits.
     *
     * [PeerConnection.restartIce] and an exchange of descriptions bring it back; [IceRestartPolicy] can ask for that by itself. Without
     * either it is over after [WebRtcConfig.lostPathPatience], as [Failed]. A server that answers clients has nothing to do here: a client that
     * has gone ends by itself.
     */
    public class Lost(
        public val why: PeerConnectionFailureReason.NoPath,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is Lost && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Lost(why=$why)"
    }

    /**
     * The session is over, for [why], and nothing brings it back: what it had is closed, and a new one is needed. A way to the peer that was
     * not found, or not found again, is here only after it was [Lost] for [WebRtcConfig.lostPathPatience].
     */
    public class Failed(
        public val why: PeerConnectionFailureReason,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is Failed && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "Failed(why=$why)"
    }

    /**
     * The session was closed in order (W3C `closed`), [by] one of the two sides. When it was the peer, everything it had sent has arrived. It
     * says nothing of a session that failed first: that one stays [Failed].
     */
    public class Closed(
        public val by: Side,
    ) : PeerConnectionState {
        override fun equals(other: Any?): Boolean = other is Closed && other.by == by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Closed(by=$by)"
    }
}

/** A moment on the clock of a session. */
internal class SessionMark(
    private val at: Nanos,
    private val now: () -> Nanos,
) : TimeMark {
    override fun elapsedNow(): Duration = (now().raw - at.raw).nanoseconds

    override fun equals(other: Any?): Boolean = other is SessionMark && other.at == at

    override fun hashCode(): Int = at.hashCode()
}

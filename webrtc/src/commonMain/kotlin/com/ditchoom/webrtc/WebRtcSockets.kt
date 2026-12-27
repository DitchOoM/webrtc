@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.webrtc

import com.ditchoom.webrtc.ice.SharedPortChannel
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where the connections of a [WebRtc] have their UDP sockets: [OwnStackConfig.sockets]. */
public sealed interface WebRtcSockets {
    /** Each connection opens sockets of its own, on each address of this host and on ports the system picks. What a client wants. */
    public data object Own : WebRtcSockets

    /**
     * All connections are on the one port [port] is a part of, which the application has opened and others may use as well: a server has HTTP/3 and
     * WebRTC on its port 443. Each client is told that port, so it is the only one a firewall has to let through.
     *
     * The port also tells every client that asks (a STUN binding request) at which address it is seen. A client on the internet can therefore name this
     * server as `stun:` in its `iceServers` and needs nobody else's.
     *
     * A connection that goes through a TURN server has a socket of its own for that.
     */
    public class On(
        public val port: WebRtcPort,
    ) : WebRtcSockets {
        override fun equals(other: Any?): Boolean = other is On && other.port === port

        override fun hashCode(): Int = port.hashCode()

        override fun toString(): String = "On($port)"
    }
}

/**
 * WebRTC's part of a UDP port that the application has opened: what it gets for `claim(WebRtcClaim)` when it shares the port. One [WebRtc] is on it, for
 * as many connections as there are. When that is closed the port gives WebRTC's datagrams to nobody, and the other protocols on it go on.
 */
public class WebRtcPort internal constructor(
    internal val channel: SharedPortChannel,
) {
    private val taken = AtomicBoolean(false)

    /** @throws IllegalArgumentException when a [WebRtc] is or was on it. */
    internal fun take(): SharedPortChannel {
        require(taken.compareAndSet(expectedValue = false, newValue = true)) { "$this has a WebRtc already: a part of a port is for one" }
        return channel
    }

    override fun toString(): String = "WebRtcPort(${channel.local})"
}

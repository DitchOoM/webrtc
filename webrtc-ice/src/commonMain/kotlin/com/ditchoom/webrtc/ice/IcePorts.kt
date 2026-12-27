package com.ditchoom.webrtc.ice

/** The local UDP ports a session's sockets may have. */
public sealed interface IcePorts {
    /** Whichever one the system picks. */
    public data object Any : IcePorts

    /**
     * Only [first] to [last], both included: what a firewall is told to let through. A connection takes one for each address of this host, and one more for
     * each address and TURN server while it looks for its way, so the range has room for as many as there are at once.
     *
     * @throws IllegalArgumentException when there is no such range.
     */
    public class Range(
        public val first: Int,
        public val last: Int,
    ) : IcePorts {
        init {
            require(first in 1..LAST_PORT && last in first..LAST_PORT) { "no range of UDP ports: $first to $last" }
        }

        override fun equals(other: kotlin.Any?): Boolean = other is Range && other.first == first && other.last == last

        override fun hashCode(): Int = first * 31 + last

        override fun toString(): String = "$first to $last"
    }

    private companion object {
        const val LAST_PORT = 65_535
    }
}

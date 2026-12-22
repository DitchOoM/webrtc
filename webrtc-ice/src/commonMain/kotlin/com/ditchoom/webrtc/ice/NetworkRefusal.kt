package com.ditchoom.webrtc.ice

import com.ditchoom.io.datagram.DatagramRefusal

/** Why the operating system would not open an end or send a datagram. */
public sealed interface NetworkRefusal {
    /** Another socket holds the address and port. */
    public data object AddressInUse : NetworkRefusal

    /** No interface of this host has the address. */
    public data object AddressNotLocal : NetworkRefusal

    /** This host has no sockets of the address's family. */
    public data object FamilyUnsupported : NetworkRefusal

    /** A firewall, a sandbox or a privacy setting does not allow it. */
    public data object NotPermitted : NetworkRefusal

    /** There is no route to the peer: the network has gone, or never reached there. */
    public data object NoRoute : NetworkRefusal

    /** The peer's host answered that nobody listens on that port. */
    public data object PeerNotListening : NetworkRefusal

    /** The datagram is larger than the way to the peer takes. */
    public sealed interface TooLarge : NetworkRefusal {
        public data object LimitUnknown : TooLarge

        /** It takes [bytes] at most. */
        public class Over(
            public val bytes: Long,
        ) : TooLarge {
            override fun equals(other: Any?): Boolean = other is Over && other.bytes == bytes

            override fun hashCode(): Int = bytes.hashCode()

            override fun toString(): String = "Over(bytes=$bytes)"
        }
    }

    /** The system has none left of [what]. */
    public class Exhausted(
        public val what: SystemResource,
    ) : NetworkRefusal {
        override fun equals(other: Any?): Boolean = other is Exhausted && other.what == what

        override fun hashCode(): Int = what.hashCode()

        override fun toString(): String = "Exhausted(what=$what)"
    }

    /** The socket is closed. */
    public data object Closed : NetworkRefusal

    /** This platform has no such socket or option. */
    public data object Unsupported : NetworkRefusal

    /** The system would not take what it was asked with, such as an address it cannot read. */
    public data object InvalidRequest : NetworkRefusal

    /** Reading or writing failed below the socket. */
    public data object InputOutput : NetworkRefusal

    /** An error that has no name here, as the system gave it. */
    public class Unmapped(
        public val code: SystemErrorCode,
    ) : NetworkRefusal {
        override fun equals(other: Any?): Boolean = other is Unmapped && other.code == code

        override fun hashCode(): Int = code.hashCode()

        override fun toString(): String = "Unmapped(code=$code)"
    }
}

/** What a system can run out of. */
public enum class SystemResource {
    /** This process has as many files and sockets open as it may. */
    ProcessDescriptors,

    /** The whole system has. */
    SystemDescriptors,

    /** Room for datagrams that wait to be sent. It comes back. */
    SendBuffers,

    Memory,
}

/** An error number and whose it is. */
public sealed interface SystemErrorCode {
    /** The platform gave no number. */
    public data object NotGiven : SystemErrorCode

    /** A POSIX `errno`. */
    public class Errno(
        public val value: Int,
    ) : SystemErrorCode {
        override fun equals(other: Any?): Boolean = other is Errno && other.value == value

        override fun hashCode(): Int = value

        override fun toString(): String = "Errno(value=$value)"
    }

    /** The [value] of an error of Apple's Network.framework or its like; [domain] is its name there. */
    public class Framework(
        public val domain: String,
        public val value: Int,
    ) : SystemErrorCode {
        override fun equals(other: Any?): Boolean = other is Framework && other.domain == domain && other.value == value

        override fun hashCode(): Int = domain.hashCode() * 31 + value

        override fun toString(): String = "Framework(domain=$domain, value=$value)"
    }
}

/** What socket's engine said, in this library's words. The one place that knows both. */
@InternalIceApi
public fun DatagramRefusal.asNetworkRefusal(): NetworkRefusal =
    when (this) {
        DatagramRefusal.WouldBlock, DatagramRefusal.NoBuffers -> NetworkRefusal.Exhausted(SystemResource.SendBuffers)
        DatagramRefusal.TooLarge.LimitUnknown -> NetworkRefusal.TooLarge.LimitUnknown
        is DatagramRefusal.TooLarge.Over -> NetworkRefusal.TooLarge.Over(limit.inWholeBytes)
        is DatagramRefusal.NoRoute -> NetworkRefusal.NoRoute
        DatagramRefusal.PortUnreachable -> NetworkRefusal.PeerNotListening
        DatagramRefusal.NotPermitted -> NetworkRefusal.NotPermitted
        DatagramRefusal.Closed -> NetworkRefusal.Closed
        DatagramRefusal.Address.InUse -> NetworkRefusal.AddressInUse
        DatagramRefusal.Address.Unavailable -> NetworkRefusal.AddressNotLocal
        DatagramRefusal.Address.FamilyUnsupported -> NetworkRefusal.FamilyUnsupported
        DatagramRefusal.Pin.Unpinnable -> NetworkRefusal.Unsupported
        is DatagramRefusal.Pin.Refused -> cause.asNetworkRefusal()
        DatagramRefusal.Descriptors.Process -> NetworkRefusal.Exhausted(SystemResource.ProcessDescriptors)
        DatagramRefusal.Descriptors.System -> NetworkRefusal.Exhausted(SystemResource.SystemDescriptors)
        is DatagramRefusal.CallRefused, DatagramRefusal.Unsupported, DatagramRefusal.IoUringUnavailable -> NetworkRefusal.Unsupported
        DatagramRefusal.Invalid -> NetworkRefusal.InvalidRequest
        DatagramRefusal.OutOfMemory -> NetworkRefusal.Exhausted(SystemResource.Memory)
        DatagramRefusal.Io -> NetworkRefusal.InputOutput
        is DatagramRefusal.Os -> NetworkRefusal.Unmapped(if (errno < 0) SystemErrorCode.NotGiven else SystemErrorCode.Errno(errno))
        is DatagramRefusal.Platform -> NetworkRefusal.Unmapped(SystemErrorCode.Framework(domain.name, code))
    }

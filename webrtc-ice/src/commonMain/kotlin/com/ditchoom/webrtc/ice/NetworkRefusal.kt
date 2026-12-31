package com.ditchoom.webrtc.ice

import com.ditchoom.io.datagram.DatagramRefusal

/** Why the operating system would not open an end or send a datagram. */
public sealed interface NetworkRefusal {
    /** Another socket holds the address and port. */
    public data object AddressInUse : NetworkRefusal

    /** Other sockets hold every port of [among] at the address. */
    public class NoPortFree(
        public val among: IcePorts.Range,
    ) : NetworkRefusal {
        override fun equals(other: Any?): Boolean = other is NoPortFree && other.among == among

        override fun hashCode(): Int = among.hashCode()

        override fun toString(): String = "NoPortFree(among=$among)"
    }

    /** No interface of this host has the address. */
    public data object AddressNotLocal : NetworkRefusal

    /** This host has no sockets of the address's family. */
    public data object FamilyUnsupported : NetworkRefusal

    /** A firewall, a sandbox or a privacy setting does not allow it. */
    public data object NotPermitted : NetworkRefusal

    /**
     * It is an address of a network beside a VPN, and the connection may not go around one ([OwnStackConfig.aroundVpn][com.ditchoom.webrtc.OwnStackConfig]). It
     * is also said of every address but the one the system sends from where the system cannot tell that its default network is no VPN, as on a desktop's JVM.
     */
    public data object BesideVpn : NetworkRefusal

    /** It is an address of a network the application has not allowed, or one of which the system does not say what it is. */
    public data object NetworkNotAllowed : NetworkRefusal

    /** There is no route to the peer: the network has gone or never reached there, or a host on the way does not pass on what we send. */
    public data object NoRoute : NetworkRefusal

    /** The peer's host answered that nobody listens on that port, or that it takes no UDP at all. */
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

    /** A JVM before 21 keeps the memory closed that its sockets are read from, until it is started with [flag]. */
    public class NativeAccessClosed(
        public val flag: String,
    ) : NetworkRefusal {
        override fun equals(other: Any?): Boolean = other is NativeAccessClosed && other.flag == flag

        override fun hashCode(): Int = flag.hashCode()

        override fun toString(): String = "NativeAccessClosed(flag=$flag)"
    }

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

    /** Multicast groups one socket may be a member of. */
    GroupMemberships,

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
        is DatagramRefusal.PeerRefusal -> asNetworkRefusal()
        // A layer's own end is told by that layer; whoever is above it has no link any more.
        DatagramRefusal.LinkRefusal.Closed,
        is DatagramRefusal.LinkRefusal.Layer,
        is DatagramRefusal.LinkRefusal.NotWatched,
        -> NetworkRefusal.Closed
        DatagramRefusal.LinkRefusal.NetworkGone -> NetworkRefusal.NoRoute
        is DatagramRefusal.LinkRefusal.Broken -> asNetworkRefusal()
        is DatagramRefusal.NotNow.ReadFailed -> why.asNetworkRefusal()
        is DatagramRefusal.NotNow -> NetworkRefusal.Exhausted(SystemResource.SendBuffers)
        is DatagramRefusal.OpenRefusal -> asNetworkRefusal()
    }

private fun DatagramRefusal.PeerRefusal.asNetworkRefusal(): NetworkRefusal =
    when (this) {
        DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown -> NetworkRefusal.TooLarge.LimitUnknown
        is DatagramRefusal.PeerRefusal.TooLarge.Over -> NetworkRefusal.TooLarge.Over(limit.inWholeBytes)
        DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused, is DatagramRefusal.PeerRefusal.Unreachable.NoRoute -> NetworkRefusal.NoRoute
        is DatagramRefusal.PeerRefusal.Unreachable.NobodyListens, is DatagramRefusal.PeerRefusal.Unreachable.Rejected ->
            NetworkRefusal.PeerNotListening
        DatagramRefusal.PeerRefusal.NotPermitted -> NetworkRefusal.NotPermitted
        is DatagramRefusal.PeerRefusal.SendFailed -> why.asNetworkRefusal()
        DatagramRefusal.PeerRefusal.NoSuchEnd -> NetworkRefusal.Closed
    }

private fun DatagramRefusal.LinkRefusal.Broken.asNetworkRefusal(): NetworkRefusal =
    when (this) {
        is DatagramRefusal.LinkRefusal.Broken.Taken -> NetworkRefusal.Closed
        DatagramRefusal.LinkRefusal.Broken.Invalid -> NetworkRefusal.InvalidRequest
        is DatagramRefusal.LinkRefusal.Broken.NotOffered -> NetworkRefusal.Unsupported
        DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> NetworkRefusal.Exhausted(SystemResource.Memory)
        DatagramRefusal.LinkRefusal.Broken.Io -> NetworkRefusal.InputOutput
        is DatagramRefusal.LinkRefusal.Broken.Os -> NetworkRefusal.Unmapped(SystemErrorCode.Errno(errno))
        is DatagramRefusal.LinkRefusal.Broken.Platform -> NetworkRefusal.Unmapped(SystemErrorCode.Framework(domain.name, code))
        is DatagramRefusal.LinkRefusal.Broken.Failed -> NetworkRefusal.Unmapped(SystemErrorCode.NotGiven)
    }

private fun DatagramRefusal.OpenRefusal.asNetworkRefusal(): NetworkRefusal =
    when (this) {
        DatagramRefusal.LinkRefusal.NetworkGone, DatagramRefusal.Pin.NetworkGone -> NetworkRefusal.NoRoute
        is DatagramRefusal.LinkRefusal.Broken -> asNetworkRefusal()
        DatagramRefusal.Address.InUse -> NetworkRefusal.AddressInUse
        DatagramRefusal.Address.Unavailable -> NetworkRefusal.AddressNotLocal
        DatagramRefusal.Address.NotPermitted, DatagramRefusal.Group.NotPermitted, DatagramRefusal.Pin.NotPermitted ->
            NetworkRefusal.NotPermitted
        DatagramRefusal.Address.FamilyUnsupported, DatagramRefusal.Address.DualStackOnly -> NetworkRefusal.FamilyUnsupported
        DatagramRefusal.Group.NotAGroup,
        DatagramRefusal.Group.NoSuchInterface,
        DatagramRefusal.Group.AlreadyJoined,
        DatagramRefusal.Group.NotJoined,
        -> NetworkRefusal.InvalidRequest
        DatagramRefusal.Group.TooMany -> NetworkRefusal.Exhausted(SystemResource.GroupMemberships)
        is DatagramRefusal.Group.Os -> NetworkRefusal.Unmapped(SystemErrorCode.Errno(errno))
        DatagramRefusal.Group.SourceNotSupported,
        DatagramRefusal.Pin.Unpinnable,
        DatagramRefusal.IoUringUnavailable,
        -> NetworkRefusal.Unsupported
        is DatagramRefusal.Pin.Refused -> cause.asNetworkRefusal()
        is DatagramRefusal.NativeAccessClosed -> NetworkRefusal.NativeAccessClosed(flag)
        DatagramRefusal.Descriptors.Process -> NetworkRefusal.Exhausted(SystemResource.ProcessDescriptors)
        DatagramRefusal.Descriptors.System -> NetworkRefusal.Exhausted(SystemResource.SystemDescriptors)
        // One that socket has got since: it is told as an error without a name, never as one it is not.
        else -> NetworkRefusal.Unmapped(SystemErrorCode.NotGiven)
    }

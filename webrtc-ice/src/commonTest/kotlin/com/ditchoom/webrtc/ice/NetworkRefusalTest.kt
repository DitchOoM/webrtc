package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.BatchCall
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PlatformDomain
import com.ditchoom.outcome.NotEncoded
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every refusal of socket's engines has its word here, and one that has none keeps its number. */
class NetworkRefusalTest {
    @Test
    fun eachHasItsWord() {
        val rows =
            listOf<Pair<DatagramRefusal, NetworkRefusal>>(
                DatagramRefusal.NotNow.WouldBlock to NetworkRefusal.Exhausted(SystemResource.SendBuffers),
                DatagramRefusal.NotNow.NoBuffers to NetworkRefusal.Exhausted(SystemResource.SendBuffers),
                DatagramRefusal.LinkRefusal.Broken.OutOfMemory to NetworkRefusal.Exhausted(SystemResource.Memory),
                DatagramRefusal.Descriptors.Process to NetworkRefusal.Exhausted(SystemResource.ProcessDescriptors),
                DatagramRefusal.Descriptors.System to NetworkRefusal.Exhausted(SystemResource.SystemDescriptors),
                DatagramRefusal.PeerRefusal.TooLarge.LimitUnknown to NetworkRefusal.TooLarge.LimitUnknown,
                DatagramRefusal.PeerRefusal.TooLarge.Over(1200.bytes) to NetworkRefusal.TooLarge.Over(1200),
                DatagramRefusal.PeerRefusal.Unreachable.Host to NetworkRefusal.NoRoute,
                DatagramRefusal.PeerRefusal.Unreachable.Interface to NetworkRefusal.NoRoute,
                DatagramRefusal.PeerRefusal.Unreachable.Network to NetworkRefusal.NoRoute,
                DatagramRefusal.PeerRefusal.Unreachable.HeaderRefused to NetworkRefusal.NoRoute,
                DatagramRefusal.PeerRefusal.Unreachable.Port to NetworkRefusal.PeerNotListening,
                DatagramRefusal.PeerRefusal.Unreachable.Protocol to NetworkRefusal.PeerNotListening,
                DatagramRefusal.PeerRefusal.NotPermitted to NetworkRefusal.NotPermitted,
                DatagramRefusal.PeerRefusal.NoSuchEnd to NetworkRefusal.Closed,
                DatagramRefusal.LinkRefusal.Closed to NetworkRefusal.Closed,
                DatagramRefusal.LinkRefusal.NetworkGone to NetworkRefusal.NoRoute,
                DatagramRefusal.Address.InUse to NetworkRefusal.AddressInUse,
                DatagramRefusal.Address.Unavailable to NetworkRefusal.AddressNotLocal,
                DatagramRefusal.Address.FamilyUnsupported to NetworkRefusal.FamilyUnsupported,
                DatagramRefusal.Address.DualStackOnly to NetworkRefusal.FamilyUnsupported,
                DatagramRefusal.Group.NotAGroup to NetworkRefusal.InvalidRequest,
                DatagramRefusal.Group.NoSuchInterface to NetworkRefusal.InvalidRequest,
                DatagramRefusal.Group.AlreadyJoined to NetworkRefusal.InvalidRequest,
                DatagramRefusal.Group.NotJoined to NetworkRefusal.InvalidRequest,
                DatagramRefusal.Group.TooMany to NetworkRefusal.Exhausted(SystemResource.GroupMemberships),
                DatagramRefusal.Group.NotPermitted to NetworkRefusal.NotPermitted,
                DatagramRefusal.Pin.Unpinnable to NetworkRefusal.Unsupported,
                DatagramRefusal.Pin.NetworkGone to NetworkRefusal.NoRoute,
                DatagramRefusal.Pin.NotPermitted to NetworkRefusal.NotPermitted,
                DatagramRefusal.Pin.Refused(DatagramRefusal.LinkRefusal.Broken.Io) to NetworkRefusal.InputOutput,
                DatagramRefusal.IoUringUnavailable to NetworkRefusal.Unsupported,
                DatagramRefusal.NativeAccessClosed("--flag") to NetworkRefusal.NativeAccessClosed("--flag"),
                DatagramRefusal.LinkRefusal.Broken.CallRefused(BatchCall.SendSeveral) to NetworkRefusal.Unsupported,
                DatagramRefusal.LinkRefusal.Broken.Unsupported to NetworkRefusal.Unsupported,
                DatagramRefusal.LinkRefusal.Broken.Invalid to NetworkRefusal.InvalidRequest,
                DatagramRefusal.LinkRefusal.Broken.Io to NetworkRefusal.InputOutput,
                DatagramRefusal.LinkRefusal.Broken.Os
                    .of(-1) to NetworkRefusal.Unmapped(SystemErrorCode.NotGiven),
                DatagramRefusal.LinkRefusal.Broken.Os
                    .of(97) to NetworkRefusal.Unmapped(SystemErrorCode.Errno(97)),
                DatagramRefusal.LinkRefusal.Broken.Aborted to NetworkRefusal.Closed,
                DatagramRefusal.LinkRefusal.Layer(NotEncoded(IllegalStateException())) to NetworkRefusal.Closed,
                DatagramRefusal.PeerRefusal.SendFailed(DatagramRefusal.LinkRefusal.Broken.Invalid) to NetworkRefusal.InvalidRequest,
                DatagramRefusal.NotNow.ReadFailed(DatagramRefusal.LinkRefusal.Broken.Io) to NetworkRefusal.InputOutput,
                DatagramRefusal.Group.Unnamed to NetworkRefusal.Unmapped(SystemErrorCode.NotGiven),
                DatagramRefusal.LinkRefusal.Broken.Platform(PlatformDomain.NetworkFramework, 50) to
                    NetworkRefusal.Unmapped(SystemErrorCode.Framework("NetworkFramework", 50)),
            )
        for ((theirs, ours) in rows) assertEquals(ours, theirs.asNetworkRefusal(), "$theirs")
    }
}

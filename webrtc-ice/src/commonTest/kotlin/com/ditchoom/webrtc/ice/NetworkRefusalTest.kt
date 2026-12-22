package com.ditchoom.webrtc.ice

import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.BatchCall
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PlatformDomain
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every refusal of socket's engines has its word here, and one that has none keeps its number. */
class NetworkRefusalTest {
    @Test
    fun eachHasItsWord() {
        val rows =
            listOf(
                DatagramRefusal.NoBuffers to NetworkRefusal.Exhausted(SystemResource.SendBuffers),
                DatagramRefusal.OutOfMemory to NetworkRefusal.Exhausted(SystemResource.Memory),
                DatagramRefusal.Descriptors.Process to NetworkRefusal.Exhausted(SystemResource.ProcessDescriptors),
                DatagramRefusal.Descriptors.System to NetworkRefusal.Exhausted(SystemResource.SystemDescriptors),
                DatagramRefusal.TooLarge.LimitUnknown to NetworkRefusal.TooLarge.LimitUnknown,
                DatagramRefusal.TooLarge.Over(1200.bytes) to NetworkRefusal.TooLarge.Over(1200),
                DatagramRefusal.NoRoute.Network to NetworkRefusal.NoRoute,
                DatagramRefusal.NoRoute.Host to NetworkRefusal.NoRoute,
                DatagramRefusal.PortUnreachable to NetworkRefusal.PeerNotListening,
                DatagramRefusal.NotPermitted to NetworkRefusal.NotPermitted,
                DatagramRefusal.Closed to NetworkRefusal.Closed,
                DatagramRefusal.Address.InUse to NetworkRefusal.AddressInUse,
                DatagramRefusal.Address.Unavailable to NetworkRefusal.AddressNotLocal,
                DatagramRefusal.Address.FamilyUnsupported to NetworkRefusal.FamilyUnsupported,
                DatagramRefusal.Pin.Unpinnable to NetworkRefusal.Unsupported,
                DatagramRefusal.Pin.Refused(DatagramRefusal.NoRoute.Network) to NetworkRefusal.NoRoute,
                DatagramRefusal.CallRefused(BatchCall.SendSeveral) to NetworkRefusal.Unsupported,
                DatagramRefusal.Unsupported to NetworkRefusal.Unsupported,
                DatagramRefusal.Invalid to NetworkRefusal.InvalidRequest,
                DatagramRefusal.Io to NetworkRefusal.InputOutput,
                DatagramRefusal.Os(-1) to NetworkRefusal.Unmapped(SystemErrorCode.NotGiven),
                DatagramRefusal.Os(97) to NetworkRefusal.Unmapped(SystemErrorCode.Errno(97)),
                DatagramRefusal.Platform(PlatformDomain.NetworkFramework, 50) to
                    NetworkRefusal.Unmapped(SystemErrorCode.Framework("NetworkFramework", 50)),
            )
        for ((theirs, ours) in rows) assertEquals(ours, theirs.asNetworkRefusal(), "$theirs")
    }
}

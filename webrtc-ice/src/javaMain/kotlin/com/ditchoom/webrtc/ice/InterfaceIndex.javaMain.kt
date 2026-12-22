package com.ditchoom.webrtc.ice

import com.ditchoom.address.InterfaceIndex
import com.ditchoom.io.datagram.Via
import java.net.NetworkInterface
import java.net.SocketException

internal actual fun indexOf(id: NetworkId): Via =
    try {
        NetworkInterface.getByName(id.value)?.let { viaOf(it.index.toLong()) } ?: Via.Unknown
    } catch (
        @Suppress("SwallowedException") e: SocketException,
    ) {
        Via.Unknown // the interface went while it was asked for
    }

/** The JDK says -1 of an interface without an index. */
private fun viaOf(index: Long): Via = if (index > 0) Via.of(InterfaceIndex(index)) else Via.Unknown
